/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.builder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.google.common.collect.ImmutableMap;
import io.prometheus.client.Collector;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Test;

public class CollectionGaugeTest {

  private static final String CLIENTS_BY_USER =
      "org.apache.cassandra.metrics.Client.ConnectedNativeClientsByUser";
  private static final String CONNECTIONS = "org.apache.cassandra.metrics.Client.Connections";
  private static final String CLIENTS_BY_PROTOCOL_VERSION =
      "org.apache.cassandra.metrics.Client.ClientsByProtocolVersion";
  private static final String PENDING_TASKS_BY_TABLE =
      "org.apache.cassandra.metrics.Compaction.PendingTasksByTableName";

  @Test
  public void exportsConnectedClientsByUser() {
    // Arrange
    Map<String, Integer> values = ImmutableMap.of("CN=alice,OU=Users", 3, "bob", 1);

    // Act
    Map<Map<String, String>, Double> samples = export(CLIENTS_BY_USER, values);

    // Assert
    assertEquals(
        ImmutableMap.of(
            ImmutableMap.of("user", "CN=alice,OU=Users"), 3.0, ImmutableMap.of("user", "bob"), 1.0),
        samples);
  }

  @Test
  public void exportsPendingCompactionsByKeyspaceAndTable() {
    // Arrange
    Map<String, Map<String, Integer>> values =
        ImmutableMap.of("ks1", ImmutableMap.of("t1", 3, "t2", 1), "ks2", ImmutableMap.of("t1", 5));

    // Act
    Map<Map<String, String>, Double> samples = export(PENDING_TASKS_BY_TABLE, values);

    // Assert
    assertEquals(
        ImmutableMap.of(
            ImmutableMap.of("keyspace", "ks1", "table", "t1"), 3.0,
            ImmutableMap.of("keyspace", "ks1", "table", "t2"), 1.0,
            ImmutableMap.of("keyspace", "ks2", "table", "t1"), 5.0),
        samples);
  }

  @Test
  public void countsConnectionsSharingTheSameLabels() {
    // Arrange
    List<Map<String, String>> rows =
        Arrays.asList(
            connection("/10.0.0.1:50001", "alice", "71267", "ks1"),
            connection("/10.0.0.2:50002", "alice", "12", "ks1"),
            connection("/10.0.0.3:50003", "bob", "5", "ks1"));

    // Act
    Map<Map<String, String>, Double> samples = export(CONNECTIONS, rows);

    // Assert
    assertEquals(
        ImmutableMap.of(connectionLabels("alice", "ks1"), 2.0, connectionLabels("bob", "ks1"), 1.0),
        samples);
  }

  @Test
  public void exportsConnectionsWithoutKeyspaceAsUndefinedKeyspace() {
    // Arrange
    List<Map<String, String>> rows =
        Collections.singletonList(connection("/10.0.0.1:50001", "alice", "12", ""));

    // Act
    Map<Map<String, String>, Double> samples = export(CONNECTIONS, rows);

    // Assert
    assertEquals(ImmutableMap.of(connectionLabels("alice", "undefined"), 1.0), samples);
  }

  @Test
  public void countsClientsByProtocolVersion() {
    // Arrange
    List<Map<String, String>> rows =
        Arrays.asList(
            recentClient("/10.0.0.1", "5/v5"),
            recentClient("/10.0.0.2", "5/v5"),
            recentClient("/10.0.0.3", "4/v4"));

    // Act
    Map<Map<String, String>, Double> samples = export(CLIENTS_BY_PROTOCOL_VERSION, rows);

    // Assert
    assertEquals(
        ImmutableMap.of(
            ImmutableMap.of("protocol_version", "5/v5"), 2.0,
            ImmutableMap.of("protocol_version", "4/v4"), 1.0),
        samples);
  }

  @Test
  public void exportsNoSampleForEmptyCollections() {
    // Act & Assert
    assertTrue(export(CLIENTS_BY_USER, Collections.emptyMap()).isEmpty());
    assertTrue(export(PENDING_TASKS_BY_TABLE, Collections.emptyMap()).isEmpty());
    assertTrue(export(CONNECTIONS, Collections.emptyList()).isEmpty());
    assertTrue(export(CLIENTS_BY_PROTOCOL_VERSION, Collections.emptyList()).isEmpty());
  }

  @Test
  public void keepsTheNameAndLabelsOfTheDefinition() {
    // Arrange
    CassandraMetricDefinition definition =
        new CassandraMetricDefinition(
            "clients", CLIENTS_BY_USER, Arrays.asList("rack"), Arrays.asList("rack1"));

    // Act
    List<Collector.MetricFamilySamples.Sample> samples =
        CollectionGauge.forMetric(CLIENTS_BY_USER)
            .getSamples(() -> ImmutableMap.of("alice", 1), definition);

    // Assert
    assertEquals(
        Collections.singletonList(
            new Collector.MetricFamilySamples.Sample(
                "clients", Arrays.asList("rack", "user"), Arrays.asList("rack1", "alice"), 1.0)),
        samples);
  }

  /**
   * Cassandra 4.0 renamed connectedNativeClientsByUser to ConnectedNativeClientsByUser, but DSE 6.8
   * still uses the old name.
   */
  @Test
  public void ignoresTheCaseOfTheMetricName() {
    // Act
    CollectionGauge<?> gauge =
        CollectionGauge.forMetric(
            "org.apache.cassandra.metrics.Client.connectedNativeClientsByUser");

    // Assert
    assertSame(CollectionGauge.forMetric(CLIENTS_BY_USER), gauge);
  }

  @Test
  public void doesNotSupportOtherMetrics() {
    // Act & Assert
    assertNull(CollectionGauge.forMetric("org.apache.cassandra.metrics.Client.SomeFutureMap"));
  }

  /** Returns the value of each sample by its labels. */
  private static Map<Map<String, String>, Double> export(String metricName, Object value) {
    CassandraMetricDefinition definition =
        new CassandraMetricDefinition(
            "metric", metricName, Collections.emptyList(), Collections.emptyList());
    return CollectionGauge.forMetric(metricName).getSamples(() -> value, definition).stream()
        .collect(Collectors.toMap(CollectionGaugeTest::labels, sample -> sample.value));
  }

  private static Map<String, String> labels(Collector.MetricFamilySamples.Sample sample) {
    Map<String, String> labels = new HashMap<>();
    for (int i = 0; i < sample.labelNames.size(); i++) {
      labels.put(sample.labelNames.get(i), sample.labelValues.get(i));
    }
    return labels;
  }

  private static Map<String, String> connection(
      String address, String user, String requests, String keyspace) {
    return ImmutableMap.<String, String>builder()
        .put("address", address)
        .put("user", user)
        .put("version", "5")
        .put("clientOptions", "DRIVER_VERSION=4.15.0")
        .put("driverName", "DataStax Java driver")
        .put("driverVersion", "4.15.0")
        .put("requests", requests)
        .put("keyspace", keyspace)
        .put("ssl", "false")
        .put("cipher", "undefined")
        .put("protocol", "undefined")
        .build();
  }

  private static Map<String, String> connectionLabels(String user, String keyspace) {
    return ImmutableMap.of(
        "user", user,
        "driver_name", "DataStax Java driver",
        "driver_version", "4.15.0",
        "keyspace", keyspace,
        "ssl", "false");
  }

  private static Map<String, String> recentClient(String address, String protocolVersion) {
    return ImmutableMap.of(
        "inetAddress", address,
        "protocolVersion", protocolVersion,
        "lastSeenTime", "1798105735099");
  }
}
