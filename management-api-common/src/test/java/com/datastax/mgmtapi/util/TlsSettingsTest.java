/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.util;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ReferenceCountedOpenSslEngine;
import io.netty.handler.ssl.SslContextBuilder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import javax.net.ssl.SSLEngine;
import org.junit.Test;

public class TlsSettingsTest {

  private static final String TLS_12_CIPHER = "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384";
  private static final String TLS_13_CIPHER = "TLS_AES_256_GCM_SHA384";

  @Test
  public void unsetKeepsDefaults() throws Exception {
    SSLEngine defaults = SslContextBuilder.forClient().build().newEngine(ByteBufAllocator.DEFAULT);
    for (TlsSettings settings :
        asList(TlsSettings.of(null, null), TlsSettings.of(emptyList(), emptyList()))) {
      SSLEngine engine = engine(settings);
      assertEnabled(asList(defaults.getEnabledProtocols()), engine.getEnabledProtocols());
      assertEnabled(asList(defaults.getEnabledCipherSuites()), engine.getEnabledCipherSuites());
    }
  }

  @Test
  public void enablesOnlyTheGivenValues() throws Exception {
    SSLEngine engine = engine(TlsSettings.of(singletonList("TLSv1.3"), null));
    assertProtocols(engine, "TLSv1.3");

    engine =
        engine(TlsSettings.of(asList("TLSv1.2", "TLSv1.3"), asList(TLS_12_CIPHER, TLS_13_CIPHER)));
    assertProtocols(engine, "TLSv1.2", "TLSv1.3");
    assertEnabled(asList(TLS_12_CIPHER, TLS_13_CIPHER), engine.getEnabledCipherSuites());

    engine = engine(TlsSettings.of(null, singletonList(TLS_12_CIPHER)));
    assertEnabled(singletonList(TLS_12_CIPHER), engine.getEnabledCipherSuites());
  }

  @Test
  public void refusesUnknownProtocols() {
    for (String protocol : asList("TLSv1.1", "SSLv3", "1.3", "tlsv1.3", "")) {
      assertRefused(asList("TLSv1.3", protocol), null, "'" + protocol + "'");
    }
  }

  @Test
  public void refusesUnknownCipherSuites() {
    assertRefused(
        null, asList(TLS_13_CIPHER, "TLS_AES_256_GCM_SHA385"), "'TLS_AES_256_GCM_SHA385'");
  }

  @Test
  public void refusesProtocolsWithoutCipherSuite() {
    assertRefused(singletonList("TLSv1.3"), singletonList(TLS_12_CIPHER), "with TLSv1.3");
    assertRefused(asList("TLSv1.3", "TLSv1.2"), singletonList(TLS_13_CIPHER), "with TLSv1.2");
  }

  private static SSLEngine engine(TlsSettings settings) throws Exception {
    return settings
        .applyTo(SslContextBuilder.forClient())
        .build()
        .newEngine(ByteBufAllocator.DEFAULT);
  }

  private static void assertProtocols(SSLEngine engine, String... protocols) {
    List<String> expected = new ArrayList<>(asList(protocols));
    if (engine instanceof ReferenceCountedOpenSslEngine) {
      // Netty always lists this pseudo-protocol for OpenSSL, whatever is enabled
      expected.add("SSLv2Hello");
    }
    assertEnabled(expected, engine.getEnabledProtocols());
  }

  private static void assertEnabled(List<String> expected, String[] actual) {
    assertEquals(new HashSet<>(expected), new HashSet<>(asList(actual)));
  }

  private static void assertRefused(List<String> protocols, List<String> ciphers, String message) {
    IllegalArgumentException refused =
        assertThrows(IllegalArgumentException.class, () -> TlsSettings.of(protocols, ciphers));
    assertTrue(refused.getMessage(), refused.getMessage().contains(message));
  }
}
