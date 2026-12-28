/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.Assume.assumeTrue;

import com.datastax.mgmtapi.helpers.IntegrationTestUtils;
import com.datastax.mgmtapi.helpers.NettyHttpClient;
import com.datastax.mgmtapi.helpers.TestgCqlSessionBuilder;
import com.datastax.mgmtapi.resources.models.CompactRequest;
import com.datastax.mgmtapi.resources.models.Compaction;
import com.datastax.mgmtapi.resources.models.Job;
import com.datastax.mgmtapi.resources.models.KeyspaceRequest;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.http.HttpStatus;
import org.apache.http.client.utils.URIBuilder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class JobCancellationIT extends BaseDockerIsolatedIntegrationTest {
  private static final String KEYSPACE = "cancel_test";
  private static final String TABLE = "data";

  public JobCancellationIT(String version) throws IOException {
    super(version);
  }

  @Parameterized.Parameters(name = "{index}: {0}")
  public static List<String> testVersions() {
    return BaseDockerIntegrationTest.testVersions().stream()
        .filter(v -> v.startsWith("5_") || v.startsWith("6_") || v.startsWith("trunk"))
        .collect(Collectors.toList());
  }

  @Test
  public void cancelsRunningMajorCompaction() throws IOException, URISyntaxException {
    assumeTrue(IntegrationTestUtils.shouldRun());
    ensureStarted();
    NettyHttpClient client = getClient();
    String localDc =
        client
            .get(URI.create(BASE_PATH + "/metadata/localdc").toURL())
            .thenApply(this::responseAsString)
            .join();
    createKeyspace(client, localDc, KEYSPACE, 1);

    // Several SSTables of incompressible data, compacted at 1 MB/s, keep the major compaction
    // running long enough to cancel it
    try (CqlSession session =
        new TestgCqlSessionBuilder()
            .withLocalDatacenter(localDc)
            .addContactPoint(new InetSocketAddress("127.0.0.1", 9042))
            .build()) {
      session.execute(
          String.format(
              "CREATE TABLE %s.%s (id int PRIMARY KEY, payload blob) WITH compaction ="
                  + " {'class': 'SizeTieredCompactionStrategy', 'enabled': 'false'}",
              KEYSPACE, TABLE));
      PreparedStatement insert =
          session.prepare(
              String.format("INSERT INTO %s.%s (id, payload) VALUES (?, ?)", KEYSPACE, TABLE));
      Random random = new Random();
      for (int sstable = 0; sstable < 4; sstable++) {
        for (int i = 0; i < 3000; i++) {
          byte[] payload = new byte[4096];
          random.nextBytes(payload);
          session.execute(insert.bind(sstable * 3000 + i, ByteBuffer.wrap(payload)));
        }
        flush(client);
      }
    }

    setCompactionThroughput(client, 1);
    try {
      CompactRequest compactRequest =
          new CompactRequest(
              false, false, null, null, KEYSPACE, null, Collections.singletonList(TABLE));
      Pair<Integer, String> compactResponse =
          client
              .post(
                  URI.create(BASE_PATH_V1 + "/ops/tables/compact").toURL(),
                  JSON_MAPPER.writeValueAsString(compactRequest))
              .thenApply(this::responseAsCodeAndBody)
              .join();
      assertThat(compactResponse.getLeft()).isEqualTo(HttpStatus.SC_ACCEPTED);
      String jobId = compactResponse.getRight();

      await()
          .atMost(Duration.ofMinutes(1))
          .untilAsserted(() -> assertThat(tableCompactions(client)).isNotEmpty());

      URI cancelUri =
          new URIBuilder(BASE_PATH + "/ops/executor/job/cancel")
              .addParameter("job_id", jobId)
              .build();
      Pair<Integer, String> cancelResponse =
          client.post(cancelUri.toURL(), null).thenApply(this::responseAsCodeAndBody).join();
      assertThat(cancelResponse.getLeft()).isEqualTo(HttpStatus.SC_ACCEPTED);
      assertThat(cancelResponse.getRight()).isEqualTo("CANCEL_REQUESTED");

      URI jobUri =
          new URIBuilder(BASE_PATH + "/ops/executor/job").addParameter("job_id", jobId).build();
      await()
          .atMost(Duration.ofMinutes(1))
          .untilAsserted(
              () -> {
                String body = client.get(jobUri.toURL()).thenApply(this::responseAsString).join();
                Job job = JSON_MAPPER.readValue(body, Job.class);
                assertThat(job.getStatus()).isEqualTo(Job.JobStatus.CANCELLED);
              });
      assertThat(tableCompactions(client)).isEmpty();

      // A finished job can't be cancelled again
      Pair<Integer, String> secondCancel =
          client.post(cancelUri.toURL(), null).thenApply(this::responseAsCodeAndBody).join();
      assertThat(secondCancel.getLeft()).isEqualTo(HttpStatus.SC_CONFLICT);
    } finally {
      setCompactionThroughput(client, 0);
    }
  }

  private void flush(NettyHttpClient client) throws IOException {
    KeyspaceRequest flushRequest =
        new KeyspaceRequest(0, KEYSPACE, Collections.singletonList(TABLE));
    Integer status =
        client
            .post(
                URI.create(BASE_PATH + "/ops/tables/flush").toURL(),
                JSON_MAPPER.writeValueAsString(flushRequest))
            .thenApply(r -> r.status().code())
            .join();
    assertThat(status).isEqualTo(HttpStatus.SC_OK);
  }

  private void setCompactionThroughput(NettyHttpClient client, int value)
      throws URISyntaxException, IOException {
    URI uri =
        new URIBuilder(BASE_PATH + "/ops/node/compaction")
            .addParameter("value", String.valueOf(value))
            .build();
    Integer status = client.post(uri.toURL(), null).thenApply(r -> r.status().code()).join();
    assertThat(status).isEqualTo(HttpStatus.SC_OK);
  }

  private List<Compaction> tableCompactions(NettyHttpClient client) throws IOException {
    String body =
        client
            .get(URI.create(BASE_PATH_V1 + "/ops/tables/compactions").toURL())
            .thenApply(this::responseAsString)
            .join();
    List<Compaction> compactions =
        JSON_MAPPER.readValue(body, new TypeReference<List<Compaction>>() {});
    return compactions.stream()
        .filter(c -> KEYSPACE.equals(c.keyspace) && TABLE.equals(c.columnFamily))
        .collect(Collectors.toList());
  }
}
