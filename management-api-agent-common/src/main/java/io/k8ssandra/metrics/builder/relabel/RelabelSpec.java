/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.builder.relabel;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Supports a subset of ServiceMonitorSpec's relabeling rules.
 *
 * <p>- sourceLabels: [subsystem, server] separator: "@" regex: "kata@webserver" action: "drop"
 *
 * <p>Like Prometheus, the metric name is available as source_label "__name__" and the original
 * Cassandra metric name is available as "__origname__"
 *
 * <p>Gauges holding a Map or a List have additional source labels for each of their entries. The
 * keys of (nested) maps are available as "__key_1__", "__key_2__" and so on, starting from the
 * outermost map. The fields of the rows in a list are available as "__field_NAME__", for example
 * "__field_driverName__". These are not exported unless a rule copies them to a target label.
 */
public class RelabelSpec {
  public enum Action {
    drop,
    keep,
    replace
  };

  public static final String METRIC_NAME_LABELNAME = "__name__";

  public static final String CASSANDRA_METRIC_NAME_LABELNAME = "__origname__";

  private static final String KEY_LABEL_PREFIX = "__key_";

  private static final String FIELD_LABEL_PREFIX = "__field_";

  public static final String DEFAULT_SEPARATOR = "@";

  @JsonProperty("sourceLabels")
  private List<String> sourceLabels;

  @JsonProperty("targetLabel")
  private String targetLabel;

  @JsonProperty("replacement")
  private String replacement;

  @JsonProperty(value = "separator", defaultValue = DEFAULT_SEPARATOR)
  private String separator;

  @JsonProperty("regex")
  private Pattern regexp;

  @JsonProperty("action")
  private Action action = Action.replace;

  public RelabelSpec() {}

  @VisibleForTesting
  public RelabelSpec(
      List<String> sourceLabels,
      String separator,
      String regex,
      String action,
      String targetLabel,
      String replacement) {
    this.sourceLabels = sourceLabels;
    this.separator = separator;
    this.regexp = Pattern.compile(regex);
    if (!Strings.isNullOrEmpty(action)) {
      this.action = Action.valueOf(action);
    }
    this.targetLabel = targetLabel;
    this.replacement = replacement;
  }

  /** Source label for the key of a map, depth starts from 1 */
  public static String keyLabelName(int depth) {
    return KEY_LABEL_PREFIX + depth + "__";
  }

  /** Source label for the field of a row in a list */
  public static String fieldLabelName(String field) {
    return FIELD_LABEL_PREFIX + field + "__";
  }

  /** True if the rule reads the keys or the fields of a gauge holding a Map or a List */
  public boolean readsCollectionEntry() {
    return sourceLabels.stream()
        .anyMatch(l -> l.startsWith(KEY_LABEL_PREFIX) || l.startsWith(FIELD_LABEL_PREFIX));
  }

  /** True if the rule reads only the name of the metric */
  public boolean readsOnlyName() {
    return sourceLabels.stream()
        .allMatch(
            l -> l.equals(METRIC_NAME_LABELNAME) || l.equals(CASSANDRA_METRIC_NAME_LABELNAME));
  }

  public List<String> getSourceLabels() {
    return sourceLabels;
  }

  public String getTargetLabel() {
    return targetLabel;
  }

  public String getSeparator() {
    return separator;
  }

  public Pattern getRegexp() {
    return regexp;
  }

  public Action getAction() {
    return action;
  }

  public String getReplacement() {
    return replacement;
  }

  @Override
  public String toString() {
    return "RelabelSpec{"
        + "sourceLabels="
        + sourceLabels
        + ", targetLabel='"
        + targetLabel
        + '\''
        + ", replacement='"
        + replacement
        + '\''
        + ", separator='"
        + separator
        + '\''
        + ", regexp="
        + regexp
        + ", action="
        + action
        + '}';
  }
}
