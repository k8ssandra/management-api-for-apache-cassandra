/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.config;

import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class LabelConfiguration {

  @JsonProperty("env")
  private Map<String, String> envVariables;

  public LabelConfiguration() {}

  public Map<String, String> getEnvVariables() {
    return envVariables;
  }
}
