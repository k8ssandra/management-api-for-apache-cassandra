/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.builder;

import com.codahale.metrics.Gauge;
import io.k8ssandra.metrics.builder.relabel.RelabelSpec;
import io.prometheus.client.Collector.MetricFamilySamples.Sample;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Exports a gauge holding a Map or a List as one sample per combination of labels.
 *
 * <p>The value is flattened to entries. The keys of the maps and the fields of the rows are
 * available to the relabeling rules as source labels, and only the rules decide which labels are
 * exported:
 *
 * <ul>
 *   <li>{shop={orders=3}} is a single entry with the value 3, __key_1__="shop" and
 *       __key_2__="orders"
 *   <li>[{user=alice, requests=12}] is a single entry with the value 1, __field_user__="alice" and
 *       __field_requests__="12"
 * </ul>
 *
 * <p>Entries which have the same labels after relabeling are summed. Entries which no rule has
 * labeled are not exported.
 */
class CollectionGauge {
  private static final Logger logger = LoggerFactory.getLogger(CollectionGauge.class);

  /** HCD's MaxOverlapsMap has values such as "3 (per shard: [1, 3])" */
  private static final Pattern LEADING_NUMBER = Pattern.compile("(-?\\d+(?:\\.\\d+)?)(?:\\s.*)?");

  private final Gauge<?> gauge;
  private final CassandraMetricDefinition proto;
  private final CassandraMetricNameParser parser;
  private final Set<String> sourceLabels;

  /**
   * Relabeled entries of the previous scrape, to avoid running all the rules for each entry in
   * every scrape. Empty if no rule has labeled the entry.
   */
  private Map<Map<String, String>, Optional<CassandraMetricDefinition>> relabeled = new HashMap<>();

  private boolean skipLogged = false;

  CollectionGauge(
      Gauge<?> gauge, CassandraMetricDefinition proto, CassandraMetricNameParser parser) {
    this.gauge = gauge;
    this.proto = proto;
    this.parser = parser;
    this.sourceLabels = parser.getSourceLabels();
  }

  static boolean isCollection(Object value) {
    return value instanceof Map || value instanceof Collection;
  }

  void addSamples(List<Sample> samples) {
    Map<Map<String, String>, Double> entries = new LinkedHashMap<>();
    flatten(gauge.getValue(), 1, Collections.emptyMap(), entries);

    Map<Map<String, String>, Optional<CassandraMetricDefinition>> current = new HashMap<>();
    Map<List<List<String>>, Double> values = new LinkedHashMap<>();
    entries.forEach(
        (entryLabels, value) -> {
          Optional<CassandraMetricDefinition> definition = relabeled.get(entryLabels);
          if (definition == null) {
            definition = parser.parseCollectionEntry(proto.getDropWizardName(), entryLabels);
            if (!definition.isPresent()) {
              logSkipped("has no relabeling rules for its entries");
            }
          }
          current.put(entryLabels, definition);
          definition
              .filter(CassandraMetricDefinition::isKeep)
              .ifPresent(
                  d ->
                      values.merge(
                          Arrays.asList(d.getLabelNames(), d.getLabelValues()),
                          value,
                          Double::sum));
        });
    relabeled = current;

    // The name is always from the proto, all the samples have to be in the same family
    values.forEach(
        (labels, value) ->
            samples.add(new Sample(proto.getMetricName(), labels.get(0), labels.get(1), value)));
  }

  private void flatten(
      Object value,
      int depth,
      Map<String, String> entryLabels,
      Map<Map<String, String>, Double> entries) {
    if (value instanceof Map) {
      String keyLabel = RelabelSpec.keyLabelName(depth);
      ((Map<?, ?>) value)
          .forEach(
              (key, child) ->
                  flatten(child, depth + 1, withLabel(entryLabels, keyLabel, key), entries));
    } else if (value instanceof Collection) {
      for (Object row : (Collection<?>) value) {
        if (row instanceof Map) {
          Map<String, String> rowLabels = entryLabels;
          for (Map.Entry<?, ?> field : ((Map<?, ?>) row).entrySet()) {
            rowLabels =
                withLabel(
                    rowLabels,
                    RelabelSpec.fieldLabelName(String.valueOf(field.getKey())),
                    field.getValue());
          }
          entries.merge(rowLabels, 1.0, Double::sum);
        } else {
          logUnsupported(row);
        }
      }
    } else if (value instanceof Number) {
      entries.merge(entryLabels, ((Number) value).doubleValue(), Double::sum);
    } else {
      Matcher matcher = LEADING_NUMBER.matcher(String.valueOf(value));
      if (value instanceof String && matcher.matches()) {
        entries.merge(entryLabels, Double.parseDouble(matcher.group(1)), Double::sum);
      } else {
        logUnsupported(value);
      }
    }
  }

  /**
   * Labels which aren't read by any rule are left out. Otherwise fields such as the port of the
   * client or the request count would make every row unique.
   */
  private Map<String, String> withLabel(Map<String, String> labels, String name, Object value) {
    if (!sourceLabels.contains(name)) {
      return labels;
    }
    Map<String, String> copy = new HashMap<>(labels);
    copy.put(name, value == null ? "" : value.toString());
    return copy;
  }

  private void logUnsupported(Object value) {
    logSkipped("has values of unsupported type " + (value == null ? null : value.getClass()));
  }

  /** Logged once for each gauge, not in every scrape */
  private void logSkipped(String reason) {
    if (!skipLogged) {
      skipLogged = true;
      logger.debug("Gauge {} {}, skipping them", proto.getDropWizardName(), reason);
    }
  }
}
