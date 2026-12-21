/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.util;

import io.netty.handler.ssl.SslProvider;

public final class TlsProtocols {

  public static final String TLS_1_2 = "1.2";
  public static final String TLS_1_3 = "1.3";

  private TlsProtocols() {}

  /**
   * Maps a minimum TLS version ("1.2" or "1.3") to the protocol names for {@code
   * SslContextBuilder.protocols(...)}.
   *
   * @return null when minVersion is null or empty, which leaves the provider's defaults in place
   * @throws IllegalArgumentException for an unknown version, or "1.3" on a provider without TLS 1.3
   */
  public static String[] forMinVersion(String minVersion, SslProvider provider) {
    if (minVersion == null || minVersion.trim().isEmpty()) {
      return null;
    }
    boolean tls13Supported = SslProvider.isTlsv13Supported(provider);
    switch (minVersion.trim()) {
      case TLS_1_2:
        return tls13Supported ? new String[] {"TLSv1.3", "TLSv1.2"} : new String[] {"TLSv1.2"};
      case TLS_1_3:
        if (!tls13Supported) {
          throw new IllegalArgumentException(
              "TLS minimum version 1.3 requested, but the "
                  + provider
                  + " TLS provider does not support TLS 1.3");
        }
        return new String[] {"TLSv1.3"};
      default:
        throw new IllegalArgumentException(
            "Unsupported TLS minimum version '" + minVersion + "', expected 1.2 or 1.3");
    }
  }
}
