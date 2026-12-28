/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.datastax.mgmtapi.shims.CassandraAPI;
import com.datastax.mgmtapi.util.Job;
import com.datastax.mgmtapi.util.JobExecutor;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.Notification;
import javax.management.NotificationFilter;
import javax.management.NotificationListener;
import org.apache.cassandra.service.StorageService;
import org.apache.cassandra.utils.Pair;
import org.apache.cassandra.utils.progress.ProgressEventType;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.slf4j.LoggerFactory;

public class JobExecutorTest {

  @Mock private StorageService storageService;
  @Mock private CassandraAPI cassandraApi;

  private JobExecutor jobExecutor;
  private NotificationListener repairListener;
  private AutoCloseable mocks;

  @Before
  public void setUp() {
    mocks = MockitoAnnotations.openMocks(this);
    ShimLoader.instance = () -> cassandraApi;
    when(cassandraApi.getStorageService()).thenReturn(storageService);

    jobExecutor = new JobExecutor();

    ArgumentCaptor<NotificationListener> listenerCaptor =
        ArgumentCaptor.forClass(NotificationListener.class);
    ArgumentCaptor<NotificationFilter> filterCaptor =
        ArgumentCaptor.forClass(NotificationFilter.class);
    verify(storageService, atLeastOnce())
        .addNotificationListener(listenerCaptor.capture(), filterCaptor.capture(), isNull());
    repairListener = listenerCaptor.getValue();
  }

  @After
  public void tearDown() throws Exception {
    mocks.close();
  }

  @Test
  public void testSnapshotJobsHasIndependentCacheMembership() {
    assertTrue(jobExecutor.snapshotJobs().isEmpty());
    Job first = jobExecutor.createJob("repair", "repair-1");
    List<Job> snapshot = jobExecutor.snapshotJobs();

    jobExecutor.createJob("repair", "repair-2");
    assertEquals(Collections.singletonList(first), snapshot);
    assertEquals(2, jobExecutor.snapshotJobs().size());
    assertThrows(UnsupportedOperationException.class, snapshot::clear);
  }

  @Test
  public void testSubmittedJobRecordsStartTime() throws Exception {
    Pair<String, CompletableFuture<Void>> submitted = jobExecutor.submit("cleanup", () -> {});
    submitted.right.get(5, TimeUnit.SECONDS);
    Job job = jobExecutor.getJobWithId(submitted.left);
    assertTrue(job.getStartTime() >= job.getSubmitTime());
    assertTrue(job.getFinishedTime() >= job.getStartTime());
    assertEquals(Job.JobStatus.COMPLETED, job.getStatus());
  }

  @Test
  public void testSnapshotJobsRespectsCacheLimit() {
    for (int i = 0; i < 1100; i++) {
      jobExecutor.createJob("repair", "repair-" + i);
    }
    assertEquals(1000, jobExecutor.snapshotJobs().size());
  }

  @Test
  public void testRepairListenerRecordsSuccessfulLifecycleEvents() {
    Job job = jobExecutor.createJob("repair", "repair-7");

    repairListener.handleNotification(
        createRepairNotification(7, ProgressEventType.START, "started"), null);
    repairListener.handleNotification(
        createRepairNotification(7, ProgressEventType.SUCCESS, "succeeded"), null);
    repairListener.handleNotification(
        createRepairNotification(7, ProgressEventType.COMPLETE, "complete"), null);

    Job updatedJob = jobExecutor.getJobWithId("repair-7");
    assertEquals(job, updatedJob);
    assertEquals(Job.JobStatus.COMPLETED, updatedJob.getStatus());
    assertEquals(3, updatedJob.getStatusChanges().size());
    assertEquals(ProgressEventType.START, updatedJob.getStatusChanges().get(0).getStatus());
    assertEquals(ProgressEventType.SUCCESS, updatedJob.getStatusChanges().get(1).getStatus());
    assertEquals(ProgressEventType.COMPLETE, updatedJob.getStatusChanges().get(2).getStatus());
    assertTrue(updatedJob.getFinishedTime() > 0);
    assertNull(updatedJob.getError());
  }

  @Test
  public void testRepairListenerRecordsErrorAndAbortEvents() {
    jobExecutor.createJob("repair", "repair-8");
    jobExecutor.createJob("repair", "repair-9");

    repairListener.handleNotification(
        createRepairNotification(8, ProgressEventType.ERROR, "error"), null);
    repairListener.handleNotification(
        createRepairNotification(9, ProgressEventType.ABORT, "abort"), null);

    assertFailedJob("repair-8", ProgressEventType.ERROR, "error");
    assertFailedJob("repair-9", ProgressEventType.ABORT, "abort");
  }

  @Test
  public void testIgnoredRepairEventsAreNotRecorded() {
    Job job = jobExecutor.createJob("repair", "repair-10");

    repairListener.handleNotification(
        createRepairNotification(10, ProgressEventType.NOTIFICATION, "notification"), null);
    repairListener.handleNotification(
        createRepairNotification(10, ProgressEventType.PROGRESS, "progress"), null);

    assertTrue(job.getStatusChanges().isEmpty());
    assertEquals(Job.JobStatus.WAITING, job.getStatus());
  }

  @Test
  public void testStatusChangesAreReturnedAsDefensiveSnapshot() {
    Job job = jobExecutor.createJob("repair", "repair-11");
    repairListener.handleNotification(
        createRepairNotification(11, ProgressEventType.START, "started"), null);

    List<Job.StatusChange> snapshot = job.getStatusChanges();
    repairListener.handleNotification(
        createRepairNotification(11, ProgressEventType.SUCCESS, "succeeded"), null);

    assertEquals(1, snapshot.size());
    assertEquals(2, job.getStatusChanges().size());
  }

  @Test
  public void testGetJobStatusCanReadWhileListenerAppendsStatusChanges() throws Exception {
    NodeOpsProvider.service = jobExecutor;
    NodeOpsProvider nodeOpsProvider = new NodeOpsProvider();
    jobExecutor.createJob("repair", "repair-12");

    ExecutorService executorService = Executors.newFixedThreadPool(2);
    CountDownLatch startLatch = new CountDownLatch(1);
    try {
      Future<?> writer =
          executorService.submit(
              () -> {
                await(startLatch);
                for (int i = 0; i < 250; i++) {
                  repairListener.handleNotification(
                      createRepairNotification(12, ProgressEventType.SUCCESS, "success-" + i),
                      null);
                }
                repairListener.handleNotification(
                    createRepairNotification(12, ProgressEventType.COMPLETE, "complete"), null);
              });

      Future<?> reader =
          executorService.submit(
              () -> {
                await(startLatch);
                for (int i = 0; i < 250; i++) {
                  Map<String, String> status = nodeOpsProvider.getJobStatus("repair-12");
                  assertFalse(status.isEmpty());
                  assertEquals("repair-12", status.get("id"));
                }
              });

      startLatch.countDown();
      writer.get(10, TimeUnit.SECONDS);
      reader.get(10, TimeUnit.SECONDS);
    } finally {
      executorService.shutdownNow();
    }

    assertEquals(Job.JobStatus.COMPLETED, jobExecutor.getJobWithId("repair-12").getStatus());
  }

  @Test
  public void testMissingRepairJobLifecycleNotificationIsSilentlyIgnored() {
    Logger logger = (Logger) LoggerFactory.getLogger(JobExecutor.class);
    ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
    listAppender.start();
    logger.addAppender(listAppender);

    try {
      repairListener.handleNotification(
          createRepairNotification(999, ProgressEventType.COMPLETE, "complete"), null);

      assertTrue(listAppender.list.isEmpty());
    } finally {
      logger.detachAppender(listAppender);
      listAppender.stop();
    }
  }

  @Test
  public void testMissingRepairJobProgressNotificationRemainsSilent() {
    Logger logger = (Logger) LoggerFactory.getLogger(JobExecutor.class);
    ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
    listAppender.start();
    logger.addAppender(listAppender);

    try {
      repairListener.handleNotification(
          createRepairNotification(999, ProgressEventType.PROGRESS, "progress"), null);

      assertTrue(listAppender.list.isEmpty());
    } finally {
      logger.detachAppender(listAppender);
      listAppender.stop();
    }
  }

  @Test
  public void testCancelUnknownJob() {
    assertEquals(JobExecutor.CancelResult.NOT_FOUND, jobExecutor.cancel("missing"));
  }

  @Test
  public void testCancelFinishedJob() throws Exception {
    Pair<String, CompletableFuture<Void>> submitted = jobExecutor.submit("cleanup", () -> {});
    submitted.right.get(5, TimeUnit.SECONDS);

    assertEquals(JobExecutor.CancelResult.ALREADY_FINISHED, jobExecutor.cancel(submitted.left));
    assertEquals(Job.JobStatus.COMPLETED, jobExecutor.getJobWithId(submitted.left).getStatus());
  }

  @Test
  public void testCancelQueuedJobNeverRunsIt() throws Exception {
    CountDownLatch blockerStarted = new CountDownLatch(1);
    CountDownLatch releaseBlocker = new CountDownLatch(1);
    Pair<String, CompletableFuture<Void>> blocker =
        jobExecutor.submit(
            "cleanup",
            () -> {
              blockerStarted.countDown();
              await(releaseBlocker);
            });
    assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

    AtomicBoolean queuedRan = new AtomicBoolean();
    Pair<String, CompletableFuture<Void>> queued =
        jobExecutor.submit("flush", () -> queuedRan.set(true));

    assertEquals(JobExecutor.CancelResult.CANCELLED, jobExecutor.cancel(queued.left));
    Job queuedJob = jobExecutor.getJobWithId(queued.left);
    assertEquals(Job.JobStatus.CANCELLED, queuedJob.getStatus());
    assertTrue(queuedJob.getFinishedTime() > 0);

    releaseBlocker.countDown();
    blocker.right.get(5, TimeUnit.SECONDS);
    queued.right.get(5, TimeUnit.SECONDS);

    assertFalse(queuedRan.get());
    assertEquals(0, queuedJob.getStartTime());
    assertEquals(Job.JobStatus.CANCELLED, queuedJob.getStatus());
    assertEquals(Job.JobStatus.COMPLETED, jobExecutor.getJobWithId(blocker.left).getStatus());
  }

  @Test
  public void testCancelRunningJobWithoutCanceller() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Pair<String, CompletableFuture<Void>> submitted =
        jobExecutor.submit(
            "move",
            () -> {
              started.countDown();
              await(release);
            });
    assertTrue(started.await(5, TimeUnit.SECONDS));

    assertEquals(JobExecutor.CancelResult.NOT_CANCELLABLE, jobExecutor.cancel(submitted.left));

    release.countDown();
    submitted.right.get(5, TimeUnit.SECONDS);
    Job job = jobExecutor.getJobWithId(submitted.left);
    assertFalse(job.isCancelRequested());
    assertEquals(Job.JobStatus.COMPLETED, job.getStatus());
  }

  @Test
  public void testCancelRunningJobInvokesCancellerUntilJobStops() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    // Mimics an operation that starts new tasks after the previous ones were stopped, so the
    // canceller has to be invoked more than once
    CountDownLatch stopped = new CountDownLatch(3);
    AtomicInteger cancellerCalls = new AtomicInteger();
    AtomicBoolean sawCancelled = new AtomicBoolean();
    Pair<String, CompletableFuture<Void>> submitted =
        jobExecutor.submit(
            "CLEANUP",
            isCancelled -> {
              started.countDown();
              await(stopped);
              sawCancelled.set(isCancelled.getAsBoolean());
              throw new RuntimeException("Compaction interrupted");
            },
            () -> {
              cancellerCalls.incrementAndGet();
              stopped.countDown();
            });
    assertTrue(started.await(5, TimeUnit.SECONDS));

    assertEquals(JobExecutor.CancelResult.CANCEL_REQUESTED, jobExecutor.cancel(submitted.left));
    // A second request must not start another canceller loop
    assertEquals(JobExecutor.CancelResult.CANCEL_REQUESTED, jobExecutor.cancel(submitted.left));

    submitted.right.get(5, TimeUnit.SECONDS);
    Job job = jobExecutor.getJobWithId(submitted.left);
    assertTrue(sawCancelled.get());
    assertEquals(Job.JobStatus.CANCELLED, job.getStatus());
    assertTrue(job.getFinishedTime() > 0);
    assertEquals(JobExecutor.CancelResult.ALREADY_FINISHED, jobExecutor.cancel(submitted.left));

    // The canceller loop ends once the job has finished
    int callsAfterFinish = cancellerCalls.get();
    Thread.sleep(JobExecutor.CANCEL_RETRY_INTERVAL_MS * 3);
    assertTrue(cancellerCalls.get() <= callsAfterFinish + 1);
  }

  @Test
  public void testCancelledJobThatCompletesNormallyIsCompleted() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Pair<String, CompletableFuture<Void>> submitted =
        jobExecutor.submit(
            "CLEANUP",
            isCancelled -> {
              started.countDown();
              await(release);
            },
            release::countDown);
    assertTrue(started.await(5, TimeUnit.SECONDS));

    assertEquals(JobExecutor.CancelResult.CANCEL_REQUESTED, jobExecutor.cancel(submitted.left));
    submitted.right.get(5, TimeUnit.SECONDS);

    assertEquals(Job.JobStatus.COMPLETED, jobExecutor.getJobWithId(submitted.left).getStatus());
  }

  @Test
  public void testCancelRepairJob() throws Exception {
    Job job = jobExecutor.createJob("repair", "repair-13");
    CountDownLatch cancellerCalled = new CountDownLatch(1);
    job.setCanceller(cancellerCalled::countDown);
    repairListener.handleNotification(
        createRepairNotification(13, ProgressEventType.START, "started"), null);

    assertEquals(JobExecutor.CancelResult.CANCEL_REQUESTED, jobExecutor.cancel("repair-13"));
    assertTrue(cancellerCalled.await(5, TimeUnit.SECONDS));

    repairListener.handleNotification(
        createRepairNotification(13, ProgressEventType.ERROR, "terminated"), null);
    repairListener.handleNotification(
        createRepairNotification(13, ProgressEventType.COMPLETE, "finished with error"), null);

    assertEquals(Job.JobStatus.CANCELLED, job.getStatus());
    assertEquals("terminated", job.getError().getMessage());
    assertTrue(job.getFinishedTime() > 0);
  }

  @Test
  public void testRepairJobWithoutCancellerIsNotCancellable() {
    jobExecutor.createJob("repair", "repair-14");
    assertEquals(JobExecutor.CancelResult.NOT_CANCELLABLE, jobExecutor.cancel("repair-14"));
  }

  private void assertFailedJob(
      String jobId, ProgressEventType expectedEvent, String expectedMessage) {
    Job job = jobExecutor.getJobWithId(jobId);
    assertEquals(Job.JobStatus.ERROR, job.getStatus());
    assertEquals(1, job.getStatusChanges().size());
    assertEquals(expectedEvent, job.getStatusChanges().get(0).getStatus());
    assertEquals(expectedMessage, job.getError().getMessage());
    assertTrue(job.getFinishedTime() > 0);
  }

  private static void await(CountDownLatch startLatch) {
    try {
      if (!startLatch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting to start concurrent job status test");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(e);
    }
  }

  private Notification createRepairNotification(
      int repairId, ProgressEventType progressEventType, String message) {
    Notification notification =
        new Notification("progress", "repair:" + repairId, System.nanoTime(), message);
    Map<String, Integer> userData = new HashMap<>();
    userData.put("type", progressEventType.ordinal());
    notification.setUserData(Collections.unmodifiableMap(userData));
    return notification;
  }
}
