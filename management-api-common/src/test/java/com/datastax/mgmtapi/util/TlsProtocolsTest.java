/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assume.assumeTrue;

import io.netty.handler.ssl.SslProvider;
import org.junit.Test;

public class TlsProtocolsTest {

  @Test
  public void unsetKeepsProviderDefaults() {
    assertNull(TlsProtocols.forMinVersion(null, SslProvider.JDK));
    assertNull(TlsProtocols.forMinVersion("", SslProvider.JDK));
    assertNull(TlsProtocols.forMinVersion("  ", SslProvider.JDK));
  }

  @Test
  public void mapsMinimumVersions() {
    assumeTrue(SslProvider.isTlsv13Supported(SslProvider.JDK));
    assertArrayEquals(
        new String[] {"TLSv1.3", "TLSv1.2"}, TlsProtocols.forMinVersion("1.2", SslProvider.JDK));
    assertArrayEquals(new String[] {"TLSv1.3"}, TlsProtocols.forMinVersion("1.3", SslProvider.JDK));
    assertArrayEquals(
        new String[] {"TLSv1.3"}, TlsProtocols.forMinVersion(" 1.3 ", SslProvider.JDK));
  }

  @Test(expected = IllegalArgumentException.class)
  public void refusesUnknownVersion() {
    TlsProtocols.forMinVersion("TLSv1.3", SslProvider.JDK);
  }

  @Test(expected = IllegalArgumentException.class)
  public void refusesOlderVersions() {
    TlsProtocols.forMinVersion("1.1", SslProvider.JDK);
  }
}
