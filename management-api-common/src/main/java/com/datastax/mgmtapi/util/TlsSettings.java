/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.util;

import io.netty.handler.ssl.IdentityCipherSuiteFilter;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.SSLContext;

/** The TLS protocols and cipher suites a server accepts. */
public final class TlsSettings {

  private static final String TLS_1_2 = "TLSv1.2";
  private static final String TLS_1_3 = "TLSv1.3";

  private final SslProvider provider;
  private final List<String> acceptedProtocols;
  private final List<String> cipherSuites;

  private TlsSettings(
      SslProvider provider, List<String> acceptedProtocols, List<String> cipherSuites) {
    this.provider = provider;
    this.acceptedProtocols = acceptedProtocols;
    this.cipherSuites = cipherSuites;
  }

  /**
   * @param acceptedProtocols TLSv1.2 and/or TLSv1.3, or null or empty for the defaults
   * @param cipherSuites JSSE cipher suite names, or null or empty for the defaults
   * @throws IllegalArgumentException if the JVM does not support one of the values, or if an
   *     accepted protocol has no cipher suite
   */
  public static TlsSettings of(List<String> acceptedProtocols, List<String> cipherSuites) {
    List<String> protocols =
        acceptedProtocols == null ? Collections.emptyList() : acceptedProtocols;
    List<String> ciphers = cipherSuites == null ? Collections.emptyList() : cipherSuites;
    // With BoringSSL, Netty ignores a selection of TLS 1.3 cipher suites and enables all of them
    SslProvider provider = ciphers.isEmpty() ? SslContext.defaultServerProvider() : SslProvider.JDK;
    checkProtocols(protocols, provider);
    checkCipherSuites(ciphers, protocols);
    return new TlsSettings(provider, protocols, ciphers);
  }

  public SslContextBuilder applyTo(SslContextBuilder builder) {
    return builder
        .sslProvider(provider)
        .protocols(acceptedProtocols.isEmpty() ? null : acceptedProtocols.toArray(new String[0]))
        .ciphers(cipherSuites.isEmpty() ? null : cipherSuites, IdentityCipherSuiteFilter.INSTANCE);
  }

  private static void checkProtocols(List<String> protocols, SslProvider provider) {
    for (String protocol : protocols) {
      if (!TLS_1_2.equals(protocol) && !TLS_1_3.equals(protocol)) {
        throw new IllegalArgumentException(
            "Unsupported TLS protocol '" + protocol + "', expected TLSv1.2 or TLSv1.3");
      }
      if (TLS_1_3.equals(protocol) && !SslProvider.isTlsv13Supported(provider)) {
        throw new IllegalArgumentException(
            "The " + provider + " TLS provider of this JVM does not support TLSv1.3");
      }
    }
  }

  private static void checkCipherSuites(List<String> ciphers, List<String> protocols) {
    if (ciphers.isEmpty()) {
      return;
    }
    List<String> supported = supportedCipherSuites();
    for (String cipher : ciphers) {
      if (!supported.contains(cipher)) {
        throw new IllegalArgumentException(
            "Unsupported TLS cipher suite '" + cipher + "', this JVM supports " + supported);
      }
    }
    for (String protocol : protocols) {
      if (ciphers.stream().noneMatch(cipher -> isUsableWith(cipher, protocol))) {
        throw new IllegalArgumentException(
            "None of the TLS cipher suites " + ciphers + " can be used with " + protocol);
      }
    }
  }

  private static boolean isUsableWith(String cipher, String protocol) {
    // Only the names of suites older than TLS 1.3 include the key exchange, before "_WITH_"
    return TLS_1_3.equals(protocol) != cipher.contains("_WITH_");
  }

  private static List<String> supportedCipherSuites() {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, null, null);
      return Arrays.asList(context.getSupportedSSLParameters().getCipherSuites());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Unable to list the supported TLS cipher suites", e);
    }
  }
}
