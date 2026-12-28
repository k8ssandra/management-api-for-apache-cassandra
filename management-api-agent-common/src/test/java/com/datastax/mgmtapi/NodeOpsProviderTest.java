/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

import com.datastax.mgmtapi.shims.CassandraAPI;
import com.datastax.mgmtapi.util.Job;
import com.datastax.mgmtapi.util.JobExecutor;
import com.datastax.oss.driver.api.core.CqlSession;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.cassandra.repair.messages.RepairOption;
import org.apache.cassandra.service.StorageService;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

public class NodeOpsProviderTest {

  @Mock private StorageService storageService;
  @Mock private JobExecutor jobExecutor;
  @Mock private CqlSession session;
  @Mock private CassandraAPI cassandraApi;

  private NodeOpsProvider nodeOpsProvider;

  @Before
  public void setUp() {
    MockitoAnnotations.openMocks(this);
    ShimLoader.instance = () -> cassandraApi;
    when(cassandraApi.getStorageService()).thenReturn(storageService);
    nodeOpsProvider = new NodeOpsProvider();
    NodeOpsProvider.service = jobExecutor;
  }

  @Test
  public void testBasicRepair() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = true;
    boolean notifications = false;
    String repairParallelism = "sequential";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "false");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "sequential");
    repairSpec.put(RepairOption.TRACE_KEY, "false");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test
  public void testAddIdentityToRole() {
    nodeOpsProvider.addIdentityToRole("spiffe://example.test/user/1", "schema_reader", 3600);

    verify(cassandraApi).addIdentityToRole("spiffe://example.test/user/1", "schema_reader", 3600);
  }

  @Test
  public void testDeleteIdentityToRole() {
    nodeOpsProvider.deleteIdentityToRole("spiffe://example.test/user/1");

    verify(cassandraApi).deleteIdentityToRole("spiffe://example.test/user/1");
  }

  @Test
  public void testCmsJobsRunInJobExecutor() {
    NodeOpsProvider.service = new JobExecutor();
    Map<String, Integer> replication = Collections.singletonMap("dc1", 3);

    assertJobStatus(Job.JobStatus.COMPLETED, nodeOpsProvider.initializeCms(null, false));
    verify(cassandraApi).initializeCms(Collections.emptyList());

    List<String> ignored = Collections.singletonList("10.0.0.1");
    assertJobStatus(Job.JobStatus.COMPLETED, nodeOpsProvider.initializeCms(ignored, false));
    verify(cassandraApi).initializeCms(ignored);

    assertJobStatus(Job.JobStatus.COMPLETED, nodeOpsProvider.reconfigureCms(replication, false));
    verify(cassandraApi).reconfigureCms(replication);

    assertJobStatus(Job.JobStatus.COMPLETED, nodeOpsProvider.resumeCmsReconfiguration(false));
    verify(cassandraApi).resumeCmsReconfiguration();
  }

  @Test
  public void testFailedCmsJobReportsReason() {
    NodeOpsProvider.service = new JobExecutor();
    doThrow(new IllegalStateException("All nodes are not yet upgraded"))
        .when(cassandraApi)
        .initializeCms(any());

    String jobId = nodeOpsProvider.initializeCms(null, false);

    assertJobStatus(Job.JobStatus.ERROR, jobId);
    assertTrue(
        nodeOpsProvider
            .getJobStatus(jobId)
            .get("error")
            .contains("All nodes are not yet upgraded"));
  }

  @Test
  public void testCmsAbortAndCancelBypassBusyJobExecutor() throws Exception {
    NodeOpsProvider.service = new JobExecutor();
    CountDownLatch reconfigurationStuck = new CountDownLatch(1);
    CountDownLatch cancelAllowed = new CountDownLatch(1);
    doAnswer(invocation -> reconfigurationStuck.await(30, TimeUnit.SECONDS))
        .when(cassandraApi)
        .reconfigureCms(any());
    doAnswer(invocation -> cancelAllowed.await(30, TimeUnit.SECONDS))
        .when(cassandraApi)
        .cancelCmsReconfiguration();
    doThrow(new IllegalStateException("Can't abort migration"))
        .when(cassandraApi)
        .abortCmsInitialization("10.0.0.1:7000");

    String reconfigureId = nodeOpsProvider.reconfigureCms(Collections.singletonMap("dc1", 3), true);

    // The call returns even though the cancellation itself is not able to proceed
    String cancelId = nodeOpsProvider.cancelCmsReconfiguration();
    assertJobStatus(Job.JobStatus.WAITING, cancelId);
    cancelAllowed.countDown();
    awaitJobStatus(Job.JobStatus.COMPLETED, cancelId);

    String abortId = nodeOpsProvider.abortCmsInitialization("10.0.0.1:7000");
    awaitJobStatus(Job.JobStatus.ERROR, abortId);
    assertTrue(
        nodeOpsProvider.getJobStatus(abortId).get("error").contains("Can't abort migration"));

    assertJobStatus(Job.JobStatus.WAITING, reconfigureId);
    reconfigurationStuck.countDown();
    awaitJobStatus(Job.JobStatus.COMPLETED, reconfigureId);
  }

  private static void awaitJobStatus(Job.JobStatus expected, String jobId)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (NodeOpsProvider.service.getJobWithId(jobId).getStatus() != expected
        && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertJobStatus(expected, jobId);
  }

  private static void assertJobStatus(Job.JobStatus expected, String jobId) {
    assertEquals(expected, NodeOpsProvider.service.getJobWithId(jobId).getStatus());
  }

  @Test
  public void testFullRepair() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    Boolean full = true;
    boolean notifications = false;
    String repairParallelism = "dc_parallel";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "false");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "dc_parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test
  public void testIncrementalRepair() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = false;
    boolean notifications = false;
    String repairParallelism = "parallel";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "true");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test
  public void testIncrementalSequentialRepair() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = false;
    boolean notifications = false;
    String repairParallelism = "sequential";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "true");
    // We expect the parallelism to be overridden to parallel
    repairSpec.put(RepairOption.PARALLELISM_KEY, "parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test
  public void testRepairWithNotifications() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = true;
    boolean notifications = true;
    String repairParallelism = "parallel";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "false");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    Job job = mock(Job.class);
    when(jobExecutor.createJob(any(), any())).thenReturn(job);
    when(job.getJobId()).thenReturn("repair-1");
    when(jobExecutor.createJob(any(), any())).thenReturn(job);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("repair-1", jobId);
  }

  @Test
  public void testRepairWithDatacenters() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = true;
    boolean notifications = false;
    String repairParallelism = "parallel";
    List<String> datacenters = Arrays.asList("dc1", "dc2");
    String ringRangeString = null;
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "false");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");
    repairSpec.put(RepairOption.DATACENTERS_KEY, "dc1,dc2");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test
  public void testRepairWithRingRange() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = true;
    boolean notifications = false;
    String repairParallelism = "parallel";
    List<String> datacenters = null;
    String ringRangeString = "0:100";
    Integer repairThreadCount = null;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "false");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");
    repairSpec.put(RepairOption.RANGES_KEY, "0:100");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test
  public void testRepairWithThreadCount() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = true;
    boolean notifications = false;
    String repairParallelism = "parallel";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = 2;

    Map<String, String> repairSpec = new HashMap<>();
    repairSpec.put(RepairOption.INCREMENTAL_KEY, "false");
    repairSpec.put(RepairOption.PARALLELISM_KEY, "parallel");
    repairSpec.put(RepairOption.TRACE_KEY, "false");
    repairSpec.put(RepairOption.JOB_THREADS_KEY, "2");

    when(cassandraApi.getStorageService()).thenReturn(storageService);
    when(storageService.repairAsync(eq(keyspace), anyMap())).thenReturn(1);

    String jobId =
        nodeOpsProvider.repair(
            keyspace,
            tables,
            full,
            notifications,
            repairParallelism,
            datacenters,
            ringRangeString,
            repairThreadCount);

    verify(storageService).repairAsync(eq(keyspace), eq(repairSpec));
    assertEquals("1", jobId);
  }

  @Test(expected = IOException.class)
  public void testRepairWithInvalidThreadCount() throws IOException {
    String keyspace = "testKeyspace";
    List<String> tables = null;
    boolean full = true;
    boolean notifications = false;
    String repairParallelism = "parallel";
    List<String> datacenters = null;
    String ringRangeString = null;
    Integer repairThreadCount = 0;

    nodeOpsProvider.repair(
        keyspace,
        tables,
        full,
        notifications,
        repairParallelism,
        datacenters,
        ringRangeString,
        repairThreadCount);
  }
}
