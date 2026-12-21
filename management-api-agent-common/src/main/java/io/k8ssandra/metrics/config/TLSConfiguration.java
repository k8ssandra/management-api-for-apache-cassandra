/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.config;

import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class TLSConfiguration {
  @JsonProperty("ca.crt")
  private String caCertPath;

  @JsonProperty("tls.crt")
  private String tlsCertPath;

  @JsonProperty("tls.key")
  private String tlsKeyPath;

  @JsonProperty("min_version")
  private String minVersion;

  public TLSConfiguration() {}

  public String getMinVersion() {
    return minVersion;
  }

  public String getCaCertPath() {
    return caCertPath;
  }

  public String getTlsCertPath() {
    return tlsCertPath;
  }

  public String getTlsKeyPath() {
    return tlsKeyPath;
  }
}
