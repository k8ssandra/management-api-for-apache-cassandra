/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import com.datastax.mgmtapi.helpers.IntegrationTestUtils;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOError;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import org.apache.commons.io.FileUtils;
import org.apache.http.HttpStatus;
import org.awaitility.Awaitility;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * Verifies MGMT_API_TLS_MIN_VERSION and the metrics endpoint's min_version in the images. Both
 * tests use the same client and certificates, so a refusal in one that the other does not see comes
 * from the TLS version.
 */
@RunWith(Parameterized.class)
public class TlsMinVersionIT extends BaseDockerIsolatedIntegrationTest {

  private static final int API_PORT = 8080;
  private static final int METRICS_PORT = 9000;
  private static final String LIVENESS = "/api/v0/probes/liveness";
  private static final String READINESS = "/api/v0/probes/readiness";
  private static final String START = "/api/v0/lifecycle/start";
  private static final String METRICS = "/metrics?name=jvm";
  private static final String CONTAINER_CONFIGS = "/opt/management-api/configs/";

  public TlsMinVersionIT(String version) throws IOException {
    super(version);
  }

  @Override
  protected ArrayList<String> getEnvironmentVars() {
    ArrayList<String> envVars = tlsEnvironmentVars();
    envVars.add("MGMT_API_TLS_MIN_VERSION=1.3");
    return envVars;
  }

  @Override
  protected File getConfigsDir() {
    return createConfigsDir("1.3");
  }

  @Test
  public void minVersion13RefusesTls12() throws Exception {
    assumeTrue(IntegrationTestUtils.shouldRun());

    awaitStatusOk(API_PORT, LIVENESS, "TLSv1.3");
    assertProtocolRefused(API_PORT, LIVENESS, "TLSv1.2");

    startDatabase();
    awaitMetrics("TLSv1.3");
    assertProtocolRefused(METRICS_PORT, METRICS, "TLSv1.2");
  }

  @Test
  public void unsetMinVersionAcceptsTls12() throws Exception {
    assumeTrue(IntegrationTestUtils.shouldRun());

    docker.stopManagementAPI();
    docker.startManagementAPI(
        version, tlsEnvironmentVars(), getUser(), getImageBuildArgs(), createConfigsDir(null));

    awaitStatusOk(API_PORT, LIVENESS, "TLSv1.3");
    assertEquals(HttpStatus.SC_OK, request("GET", API_PORT, LIVENESS, "TLSv1.2"));

    startDatabase();
    awaitMetrics("TLSv1.2");
  }

  private ArrayList<String> tlsEnvironmentVars() {
    ArrayList<String> envVars = super.getEnvironmentVars();
    envVars.add("MGMT_API_TLS_CA_CERT_FILE=" + CONTAINER_CONFIGS + "ca.crt");
    envVars.add("MGMT_API_TLS_CERT_FILE=" + CONTAINER_CONFIGS + "tls.crt");
    envVars.add("MGMT_API_TLS_KEY_FILE=" + CONTAINER_CONFIGS + "tls.key");
    return envVars;
  }

  private static File createConfigsDir(String metricsMinVersion) {
    try {
      File dir = new File(temporaryFolder.newFolder(), "configs");
      FileUtils.copyInputStreamToFile(
          testCert("mutual_auth_client_cert_chain.pem"), new File(dir, "ca.crt"));
      FileUtils.copyInputStreamToFile(testCert("mutual_auth_server.crt"), new File(dir, "tls.crt"));
      FileUtils.copyInputStreamToFile(testCert("mutual_auth_server.key"), new File(dir, "tls.key"));
      String metricsConfig =
          "endpoint:\n"
              + "  tls:\n"
              + "    ca.crt: "
              + CONTAINER_CONFIGS
              + "ca.crt\n"
              + "    tls.crt: "
              + CONTAINER_CONFIGS
              + "tls.crt\n"
              + "    tls.key: "
              + CONTAINER_CONFIGS
              + "tls.key\n";
      if (metricsMinVersion != null) {
        metricsConfig += "    min_version: \"" + metricsMinVersion + "\"\n";
      }
      FileUtils.writeStringToFile(
          new File(dir, "metrics-collector.yaml"), metricsConfig, StandardCharsets.UTF_8);
      return dir;
    } catch (IOException e) {
      throw new IOError(e);
    }
  }

  /** Opens one of the certificates or keys in the management-api-server test jar. */
  private static InputStream testCert(String name) {
    return NettyTlsClientAuthTest.class.getResourceAsStream(name);
  }

  private static void startDatabase() throws Exception {
    assertThat(request("POST", API_PORT, START, "TLSv1.3"))
        .isIn(HttpStatus.SC_CREATED, HttpStatus.SC_ACCEPTED);
    awaitStatusOk(API_PORT, READINESS, "TLSv1.3");
  }

  private static void awaitMetrics(String protocol) throws Exception {
    // The endpoint logs why it could not start, for example when the database's JVM has no TLS 1.3
    String startError =
        docker.runCommandWithOutput(
            "sh",
            "-c",
            "grep -A 5 'Unable to start metrics endpoint' /var/log/cassandra/system.log || true");
    assertThat(startError).isEmpty();
    awaitStatusOk(METRICS_PORT, METRICS, protocol);
  }

  private static void awaitStatusOk(int port, String path, String protocol) {
    Awaitility.await(protocol + " request to " + port + path)
        .atMost(Duration.ofMinutes(3))
        .pollInterval(Duration.ofSeconds(2))
        .ignoreExceptions()
        .untilAsserted(() -> assertEquals(HttpStatus.SC_OK, request("GET", port, path, protocol)));
  }

  private static void assertProtocolRefused(int port, String path, String protocol) {
    SSLException refused =
        assertThrows(SSLException.class, () -> request("GET", port, path, protocol));
    assertThat(refused).hasMessageContaining("protocol_version");
  }

  /** Sends a request with a client certificate, offering only the given TLS version. */
  private static int request(String method, int port, String path, String protocol)
      throws IOException {
    JdkSslContext context =
        (JdkSslContext)
            SslContextBuilder.forClient()
                .sslProvider(SslProvider.JDK)
                .trustManager(testCert("mutual_auth_client_cert_chain.pem"))
                .keyManager(testCert("mutual_auth_client.crt"), testCert("mutual_auth_client.key"))
                .build();
    try (SSLSocket socket =
        (SSLSocket) context.context().getSocketFactory().createSocket("localhost", port)) {
      socket.setSoTimeout((int) Duration.ofMinutes(2).toMillis());
      socket.setEnabledProtocols(new String[] {protocol});
      socket.startHandshake();
      String request =
          method
              + " "
              + path
              + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      String statusLine =
          new BufferedReader(
                  new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
              .readLine();
      if (statusLine == null) {
        throw new IOException("Connection closed without a response");
      }
      return Integer.parseInt(statusLine.split(" ")[1]);
    }
  }
}
