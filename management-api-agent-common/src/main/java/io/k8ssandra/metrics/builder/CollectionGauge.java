/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.builder;

import com.codahale.metrics.Gauge;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import io.prometheus.client.Collector;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Exports the gauges holding a Map or a List as one sample per combination of labels.
 *
 * <p>The labels are chosen for each gauge, because using every field would create new series each
 * time a client port or a request count changes.
 */
class CollectionGauge<T> {

  private static final Map<String, CollectionGauge<?>> SUPPORTED_GAUGES =
      ImmutableMap.of(
          // Cassandra:  {alice=3, bob=1}
          // Prometheus: {user="alice"} 3
          //             {user="bob"} 1
          "org.apache.cassandra.metrics.client.connectednativeclientsbyuser",
          new CollectionGauge<Map<String, Integer>>(valueByKey("user")),
          // Cassandra:  {shop={orders=3, customers=1}, billing={invoices=5}}
          // Prometheus: {keyspace="shop", table="orders"} 3
          //             {keyspace="shop", table="customers"} 1
          //             {keyspace="billing", table="invoices"} 5
          "org.apache.cassandra.metrics.compaction.pendingtasksbytablename",
          new CollectionGauge<Map<String, Map<String, Integer>>>(
              valueByNestedKeys("keyspace", "table")),
          // One row per connection, the rows with the same labels are counted together:
          // Cassandra:  [{address=/10.0.0.1:50001, requests=12, user=alice, keyspace=shop,
          //               driverName=java, driverVersion=4.15, ssl=false, ...},
          //              {address=/10.0.0.2:50002, requests=7, user=alice, keyspace=shop,
          //               driverName=java, driverVersion=4.15, ssl=false, ...}]
          // Prometheus: {user="alice", keyspace="shop",
          //              driver_name="java", driver_version="4.15", ssl="false"} 2
          "org.apache.cassandra.metrics.client.connections",
          new CollectionGauge<List<Map<String, String>>>(
              countRowsBy(
                  ImmutableMap.of(
                      "user", "user",
                      "driverName", "driver_name",
                      "driverVersion", "driver_version",
                      "keyspace", "keyspace",
                      "ssl", "ssl"))),
          // One row per recently seen client IP and protocol version:
          // Cassandra:  [{inetAddress=/10.0.0.1, protocolVersion=5/v5, lastSeenTime=1798105735099},
          //              {inetAddress=/10.0.0.2, protocolVersion=5/v5, lastSeenTime=1798105735100}]
          // Prometheus: {protocol_version="5/v5"} 2
          "org.apache.cassandra.metrics.client.clientsbyprotocolversion",
          new CollectionGauge<List<Map<String, String>>>(
              countRowsBy(ImmutableMap.of("protocolVersion", "protocol_version"))));

  /** Same placeholder as Cassandra uses for the unknown fields of a connection. */
  private static final String UNDEFINED = "undefined";

  private final Function<T, Map<Map<String, String>, Double>> transformer;

  private CollectionGauge(Function<T, Map<Map<String, String>, Double>> transformer) {
    this.transformer = transformer;
  }

  // case insensitive: The case of some names depends on the cassandra version eg.
  // connectedNativeClientsByUser
  static CollectionGauge<?> forMetric(String dropwizardName) {
    return SUPPORTED_GAUGES.get(dropwizardName.toLowerCase());
  }

  @SuppressWarnings("unchecked")
  List<Collector.MetricFamilySamples.Sample> getSamples(
      Gauge<?> gauge, CassandraMetricDefinition definition) {
    return transformer.apply((T) gauge.getValue()).entrySet().stream()
        .map(entry -> toSample(definition, entry.getKey(), entry.getValue()))
        .collect(Collectors.toList());
  }

  private static Collector.MetricFamilySamples.Sample toSample(
      CassandraMetricDefinition definition, Map<String, String> labels, double value) {
    return new Collector.MetricFamilySamples.Sample(
        definition.getMetricName(),
        Lists.newArrayList(Iterables.concat(definition.getLabelNames(), labels.keySet())),
        Lists.newArrayList(Iterables.concat(definition.getLabelValues(), labels.values())),
        value);
  }

  // The key becomes a label. valueByKey("user"):
  // {alice=3} => {{user=alice}=3.0}
  private static Function<Map<String, Integer>, Map<Map<String, String>, Double>> valueByKey(
      String labelName) {
    return values -> {
      Map<Map<String, String>, Double> valuesByLabels = new HashMap<>();
      values.forEach(
          (key, value) ->
              valuesByLabels.put(
                  ImmutableMap.of(labelName, toLabelValue(key)), value.doubleValue()));
      return valuesByLabels;
    };
  }

  // The outer and inner keys become two labels. valueByNestedKeys("keyspace", "table"):
  // {shop={orders=3}} => {{keyspace=shop, table=orders}=3.0}
  private static Function<Map<String, Map<String, Integer>>, Map<Map<String, String>, Double>>
      valueByNestedKeys(String outerLabelName, String innerLabelName) {
    return values -> {
      Map<Map<String, String>, Double> valuesByLabels = new HashMap<>();
      values.forEach(
          (outerKey, innerValues) ->
              innerValues.forEach(
                  (innerKey, value) ->
                      valuesByLabels.put(
                          ImmutableMap.of(outerLabelName, outerKey, innerLabelName, innerKey),
                          value.doubleValue())));
      return valuesByLabels;
    };
  }

  // Keeps only the given fields, then counts the identical rows. countRowsBy({user=user}):
  // [{user=alice, requests=12}, {user=alice, requests=7}] => {{user=alice}=2.0}
  private static Function<List<Map<String, String>>, Map<Map<String, String>, Double>> countRowsBy(
      Map<String, String> labelNamesByField) {
    return rows ->
        rows.stream()
            .map(row -> readLabels(row, labelNamesByField))
            .collect(Collectors.groupingBy(labels -> labels, Collectors.summingDouble(row -> 1)));
  }

  // Keeps only the given fields and renames them to labels. With {driverName=driver_name}:
  // {driverName=java, requests=12} => {driver_name=java}
  private static Map<String, String> readLabels(
      Map<String, String> row, Map<String, String> labelNamesByField) {
    Map<String, String> labels = new LinkedHashMap<>();
    labelNamesByField.forEach(
        (field, labelName) -> labels.put(labelName, toLabelValue(row.get(field))));
    return labels;
  }

  /** Cassandra uses an empty keyspace when none is used. */
  private static String toLabelValue(String value) {
    return Strings.isNullOrEmpty(value) ? UNDEFINED : value;
  }
}
