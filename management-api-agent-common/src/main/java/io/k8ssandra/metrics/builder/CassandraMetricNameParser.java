/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.builder;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import io.k8ssandra.metrics.builder.relabel.RelabelSpec;
import io.k8ssandra.metrics.config.Configuration;
import io.prometheus.client.Collector;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class CassandraMetricNameParser {
  private final List<String> defaultLabelNames;
  private final List<String> defaultLabelValues;

  private final List<RelabelSpec> replacements = new ArrayList<>();

  public CassandraMetricNameParser(
      List<String> defaultLabelNames, List<String> defaultLabelValues, Configuration config) {
    this.defaultLabelNames = new ArrayList<>(defaultLabelNames.size() + 2);
    this.defaultLabelValues = new ArrayList<>(defaultLabelValues.size() + 2);
    this.defaultLabelNames.addAll(defaultLabelNames);
    this.defaultLabelValues.addAll(defaultLabelValues);

    if (config.getLabels() != null
        && config.getLabels().getEnvVariables() != null
        && config.getLabels().getEnvVariables().size() > 0) {
      this.parseEnvVariablesAsLabels(config.getLabels().getEnvVariables());
    }

    if (config.getRelabels() != null) {
      replacements.addAll(config.getRelabels());
    }
  }

  public static CassandraMetricNameParser getDefaultParser(Configuration config) {
    return new CassandraMetricNameParser(
        CassandraMetricsTools.DEFAULT_LABEL_NAMES,
        CassandraMetricsTools.DEFAULT_LABEL_VALUES,
        config);
  }

  private void parseEnvVariablesAsLabels(Map<String, String> envSettings) {
    for (Map.Entry<String, String> entry : envSettings.entrySet()) {
      String envValue = System.getenv(entry.getValue());
      if (envValue != null) {
        defaultLabelNames.add(entry.getKey());
        defaultLabelValues.add(envValue);
      }
    }
  }

  /**
   * Parse DropwizardMetricNames to a shorter version with labels added for Prometheus use
   *
   * @param dropwizardName Original metric name in the Dropwizard MetricRegistry
   * @param suffix DropwizardExporter's _count, _total and other additional calculated metrics (not
   *     part of CassandraMetricsRegistry)
   * @return
   */
  public CassandraMetricDefinition parseDropwizardMetric(
      String dropwizardName,
      String suffix,
      List<String> additionalLabelNames,
      List<String> additionalLabelValues) {
    List<String> labelNames = Lists.newArrayList(defaultLabelNames);
    List<String> labelValues = Lists.newArrayList(defaultLabelValues);

    String metricName = cleanMetricName(dropwizardName);

    CassandraMetricDefinition metricDef =
        new CassandraMetricDefinition(metricName, dropwizardName, labelNames, labelValues);

    // Process replace rules here
    replace(dropwizardName, metricDef);

    labelNames.addAll(additionalLabelNames);
    labelValues.addAll(additionalLabelValues);

    // Reclean with suffix added
    metricDef.setMetricName(
        removeDoubleUnderscore(
            Collector.sanitizeMetricName(this.clean(metricDef.getMetricName()) + suffix)));

    return metricDef;
  }

  /**
   * Parse the name of a gauge holding a Map or a List. The labels of its entries aren't known yet,
   * so here it can only be dropped by the rules which read nothing but the name.
   */
  CassandraMetricDefinition parseCollectionGauge(String dropwizardName) {
    CassandraMetricDefinition metricDef =
        parseDropwizardMetric(dropwizardName, "", new ArrayList<>(), new ArrayList<>());
    metricDef.setKeep(true);
    applyRules(
        dropwizardName,
        metricDef,
        Collections.emptyMap(),
        replacements.stream()
            .filter(r -> r.getAction() != RelabelSpec.Action.replace && r.readsOnlyName())
            .collect(Collectors.toList()));
    return metricDef;
  }

  /**
   * Parse a single entry of a gauge holding a Map or a List.
   *
   * @param entryLabels Source labels of the entry, these are available only for the rules
   * @return Empty if no rule created labels from the entry
   */
  Optional<CassandraMetricDefinition> parseCollectionEntry(
      String dropwizardName, Map<String, String> entryLabels) {
    CassandraMetricDefinition metricDef =
        new CassandraMetricDefinition(
            cleanMetricName(dropwizardName),
            dropwizardName,
            Lists.newArrayList(defaultLabelNames),
            Lists.newArrayList(defaultLabelValues));
    boolean labeled = applyRules(dropwizardName, metricDef, entryLabels, replacements);
    return labeled ? Optional.of(metricDef) : Optional.empty();
  }

  /** All the source labels which are read by the rules */
  Set<String> getSourceLabels() {
    Set<String> sourceLabels = new HashSet<>();
    replacements.forEach(relabel -> sourceLabels.addAll(relabel.getSourceLabels()));
    return sourceLabels;
  }

  @VisibleForTesting
  public void replace(String dropwizardName, CassandraMetricDefinition metricDefinition) {
    applyRules(dropwizardName, metricDefinition, Collections.emptyMap(), replacements);
  }

  /** @return True if any of the replace rules used the entry of a gauge holding a Map or a List */
  private boolean applyRules(
      String dropwizardName,
      CassandraMetricDefinition metricDefinition,
      Map<String, String> entryLabels,
      List<RelabelSpec> rules) {
    boolean keep = true;
    boolean labeledFromEntry = false;

    // Return value is the new metricName, labelNames / labelValues are modified
    for (RelabelSpec relabel : rules) {
      // Shared code with the other filter infra.. perhaps we should just use a single impl?
      HashMap<String, String> labels =
          getLabels(
              dropwizardName,
              metricDefinition.getMetricName(),
              metricDefinition.getLabelNames(),
              metricDefinition.getLabelValues());
      labels.putAll(entryLabels);

      String separator = relabel.getSeparator();
      if (separator == null) {
        separator = RelabelSpec.DEFAULT_SEPARATOR;
      }
      StringJoiner joiner = new StringJoiner(separator);
      for (String sourceLabel : relabel.getSourceLabels()) {
        String labelValue = labels.get(sourceLabel);
        if (labelValue == null) {
          labelValue = "";
        }
        joiner.add(labelValue);
      }

      String value = joiner.toString();
      Pattern inputPattern = relabel.getRegexp();
      Matcher inputMatcher = inputPattern.matcher(value);

      switch (relabel.getAction()) {
        case replace:
          if (!inputMatcher.matches()) {
            continue;
          }

          if (relabel.getTargetLabel() == null || relabel.getTargetLabel().length() < 1) {
            // This is invalid definition, just skip it
            continue;
          }

          labeledFromEntry |= relabel.readsCollectionEntry();

          String output = inputMatcher.replaceAll(relabel.getReplacement());

          if (relabel.getTargetLabel().equals(RelabelSpec.METRIC_NAME_LABELNAME)) {
            metricDefinition.setMetricName(
                removeDoubleUnderscore(Collector.sanitizeMetricName(this.clean(output))));
          } else {
            // Not the most effective way of doing this (map would be better - but perf is not an
            // issue since this isn't done in the hotpath)
            boolean replaced = false;
            for (int i = 0; i < metricDefinition.getLabelNames().size(); i++) {
              if (metricDefinition.getLabelNames().get(i).equals(relabel.getTargetLabel())) {
                // Replace existing label value
                metricDefinition.getLabelValues().set(i, output);
                replaced = true;
              }
            }
            if (!replaced) {
              metricDefinition.getLabelNames().add(relabel.getTargetLabel());
              metricDefinition.getLabelValues().add(output);
            }
          }
          break;
        case drop:
          boolean noMatch = !relabel.getRegexp().matcher(value).matches();
          keep &= noMatch;
          break;
        case keep:
          boolean match = relabel.getRegexp().matcher(value).matches();
          keep &= match;
          break;
        default:
      }
    }

    // Set keep here and discard later in the process
    metricDefinition.setKeep(keep);
    return labeledFromEntry;
  }

  private HashMap<String, String> getLabels(
      String dropwizardName, String metricName, List<String> labelNames, List<String> labelValues) {
    HashMap<String, String> labels = new HashMap<>();
    for (int i = 0; i < labelValues.size(); i++) {
      labels.put(labelNames.get(i), labelValues.get(i));
    }

    labels.put(RelabelSpec.METRIC_NAME_LABELNAME, metricName);
    labels.put(RelabelSpec.CASSANDRA_METRIC_NAME_LABELNAME, dropwizardName);

    return labels;
  }

  private String cleanMetricName(String name) {
    return removeDoubleUnderscore(Collector.sanitizeMetricName(this.clean(name)));
  }

  private String removeDoubleUnderscore(String name) {
    name = name.replaceAll("_+", "_");
    return name;
  }

  // This is the method used in the MCAC
  private String clean(String name) {
    // Special case for coda hale metrics
    if (name.startsWith("jvm")) {
      name = name.replaceAll("\\-", "_");
      return name.toLowerCase();
    }

    name = name.replaceAll("\\s*,\\s*", ",");
    name = name.replaceAll("\\s+", "_");
    name = name.replaceAll("\\\\", "_");
    name = name.replaceAll("/", "_");

    name = name.replaceAll("[^a-zA-Z0-9\\.\\_]+", ".");
    name = name.replaceAll("\\.+", ".");
    name = name.replaceAll("_+", "_");

    // Convert camelCase to snake_case
    name = String.join("_", name.split("(?<!(^|[A-Z]))(?=[A-Z])|(?<!^)(?=[A-Z][a-z])"));
    name = name.replaceAll("\\._", "\\.");
    name = name.replaceAll("_+", "_");

    return name.toLowerCase();
  }
}
