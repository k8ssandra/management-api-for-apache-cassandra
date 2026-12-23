/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.config;

import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.k8ssandra.shaded.com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class TLSConfiguration {
  @JsonProperty("ca.crt")
  private String caCertPath;

  @JsonProperty("tls.crt")
  private String tlsCertPath;

  @JsonProperty("tls.key")
  private String tlsKeyPath;

  @JsonProperty("accepted_protocols")
  private List<String> acceptedProtocols;

  @JsonProperty("cipher_suites")
  private List<String> cipherSuites;

  public TLSConfiguration() {}

  public List<String> getAcceptedProtocols() {
    return acceptedProtocols;
  }

  public List<String> getCipherSuites() {
    return cipherSuites;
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
