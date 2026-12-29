/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.config;

import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class EndpointConfiguration {

  @JsonProperty("port")
  private int port;

  @JsonProperty("address")
  private String host;

  @JsonProperty("tls")
  private TLSConfiguration tlsConfig;

  public EndpointConfiguration() {}

  public int getPort() {
    return port;
  }

  public String getHost() {
    return host;
  }

  public TLSConfiguration getTlsConfig() {
    return tlsConfig;
  }
}
