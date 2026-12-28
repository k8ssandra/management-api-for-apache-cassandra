/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.util;

import com.datastax.mgmtapi.ShimLoader;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.management.NotificationFilter;
import org.apache.cassandra.utils.Pair;
import org.apache.cassandra.utils.progress.ProgressEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JobExecutor {
  private static final Logger logger = LoggerFactory.getLogger(JobExecutor.class);

  // How often the canceller of a running job is invoked until the job finishes. Operations such as
  // cleanup can start new compaction tasks after the previous ones were stopped.
  @VisibleForTesting public static final long CANCEL_RETRY_INTERVAL_MS = 100;

  public enum CancelResult {
    NOT_FOUND,
    ALREADY_FINISHED,
    NOT_CANCELLABLE,
    // The job was still queued and will never run
    CANCELLED,
    // The running operation is being stopped, the job status changes once it has finished
    CANCEL_REQUESTED
  }

  /** An operation that can check whether its job has been cancelled. */
  @FunctionalInterface
  public interface CancellableOperation {
    void run(BooleanSupplier isCancelled);
  }

  ExecutorService executorService = Executors.newFixedThreadPool(1);
  ScheduledExecutorService cancelService =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "mgmtapi-job-canceller");
            t.setDaemon(true);
            return t;
          });
  Cache<String, Job> jobCache = CacheBuilder.newBuilder().recordStats().maximumSize(1000).build();

  public JobExecutor() {
    createRepairListener();
  }

  private void createRepairListener() {
    ShimLoader.instance
        .get()
        .getStorageService()
        .addNotificationListener(
            (notification, handback) -> {
              final int repairNo =
                  Integer.parseInt(((String) notification.getSource()).split(":")[1]);

              String jobId = String.format("repair-%d", repairNo);
              Job job = getJobWithId(jobId);
              if (job != null) {
                Map<String, Integer> data = (Map<String, Integer>) notification.getUserData();
                ProgressEventType progress = ProgressEventType.values()[data.get("type")];

                switch (progress) {
                  case START:
                    job.setStatusChange(progress, notification.getMessage());
                    job.setStartTime(System.currentTimeMillis());
                    break;
                  case NOTIFICATION:
                  case PROGRESS:
                    break;
                  case ERROR:
                  case ABORT:
                    job.setError(new RuntimeException(notification.getMessage()));
                    job.setStatusChange(progress, notification.getMessage());
                    job.setStatus(
                        job.isCancelRequested() ? Job.JobStatus.CANCELLED : Job.JobStatus.ERROR);
                    job.setFinishedTime(System.currentTimeMillis());
                    break;
                  case SUCCESS:
                    job.setStatusChange(progress, notification.getMessage());
                    // SUCCESS / ERROR does not mean the job has completed yet (COMPLETE is that)
                    break;
                  case COMPLETE:
                    job.setStatusChange(progress, notification.getMessage());
                    if (job.getStatus() != Job.JobStatus.CANCELLED) {
                      job.setStatus(Job.JobStatus.COMPLETED);
                    }
                    job.setFinishedTime(System.currentTimeMillis());
                    break;
                }
                updateJob(job);
              }
            },
            (NotificationFilter)
                notification -> {
                  if (notification == null) {
                    return false;
                  }
                  logger.trace(
                      "Received notification: {}, {}",
                      notification.toString(),
                      notification.getSource());
                  if (notification.getType().equals("progress")) {
                    // Add error handling here as well as the getType filtering, as well as matching
                    // to some existing job
                    try {
                      String[] split = ((String) notification.getSource()).split(":");
                      if (split.length > 1) {
                        Integer.parseInt(split[1]);
                        return true;
                      }
                    } catch (NumberFormatException e) {
                      return false;
                    }
                  }
                  return false;
                },
            null);
  }

  public Pair<String, CompletableFuture<Void>> submit(String jobType, Runnable runnable) {
    return submit(jobType, isCancelled -> runnable.run(), null);
  }

  /**
   * Submits an operation that can be cancelled while it is running.
   *
   * @param canceller stops the running operation, called repeatedly after cancellation has been
   *     requested until the operation finishes. If null, the job can only be cancelled while it is
   *     still queued.
   */
  public Pair<String, CompletableFuture<Void>> submit(
      String jobType, CancellableOperation operation, Runnable canceller) {
    String jobId = UUID.randomUUID().toString();
    final Job job = createJob(jobType, jobId);
    job.setCanceller(canceller);
    job.markQueued();

    CompletableFuture<Void> submittedJob =
        CompletableFuture.runAsync(
                () -> {
                  if (!job.markStarted()) {
                    throw new CancellationException("Job was cancelled before it started");
                  }
                  operation.run(job::isCancelRequested);
                },
                executorService)
            .thenAccept(
                empty -> {
                  job.setStatus(Job.JobStatus.COMPLETED);
                  job.setFinishedTime(System.currentTimeMillis());
                  updateJob(job);
                })
            .exceptionally(
                t -> {
                  job.setStatus(
                      job.isCancelRequested() ? Job.JobStatus.CANCELLED : Job.JobStatus.ERROR);
                  job.setError(t);
                  job.setFinishedTime(System.currentTimeMillis());
                  updateJob(job);
                  return null;
                });

    logger.debug("Created a new async job {} with jobId: {}", jobType, jobId);
    return Pair.create(job.getJobId(), submittedJob);
  }

  /**
   * Cancels the job if it is still queued, or starts stopping its running operation if the job
   * supports that.
   */
  public synchronized CancelResult cancel(String jobId) {
    Job job = getJobWithId(jobId);
    if (job == null) {
      return CancelResult.NOT_FOUND;
    }
    boolean alreadyRequested = job.isCancelRequested();
    CancelResult result = job.requestCancel();
    switch (result) {
      case CANCELLED:
        job.setStatus(Job.JobStatus.CANCELLED);
        job.setFinishedTime(System.currentTimeMillis());
        updateJob(job);
        logger.info("Cancelled queued job {} with jobId: {}", job.getJobType(), jobId);
        break;
      case CANCEL_REQUESTED:
        if (!alreadyRequested) {
          logger.info("Stopping running job {} with jobId: {}", job.getJobType(), jobId);
          cancelService.execute(() -> runCanceller(job));
        }
        break;
      default:
        break;
    }
    return result;
  }

  private void runCanceller(Job job) {
    if (job.getStatus() != Job.JobStatus.WAITING) {
      return;
    }
    try {
      job.getCanceller().run();
    } catch (Exception e) {
      logger.warn("Failed to stop job {} with jobId: {}", job.getJobType(), job.getJobId(), e);
    }
    cancelService.schedule(
        () -> runCanceller(job), CANCEL_RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
  }

  public Job createJob(String jobType, String jobId) {
    final Job job = new Job(jobType, jobId);
    jobCache.put(jobId, job);
    return job;
  }

  public void updateJob(Job job) {
    jobCache.put(job.getJobId(), job);
  }

  public Job getJobWithId(String jobId) {
    return jobCache.getIfPresent(jobId);
  }

  /**
   * Return a detached, read-only snapshot of cache membership. Jobs retain their live, volatile
   * state, and their event histories are copied by {@link Job#getStatusChanges()}.
   */
  public List<Job> snapshotJobs() {
    return Collections.unmodifiableList(new ArrayList<>(jobCache.asMap().values()));
  }

  public int runningTasks() {
    return ((ThreadPoolExecutor) executorService).getActiveCount();
  }

  public int queuedTasks() {
    return ((ThreadPoolExecutor) executorService).getQueue().size();
  }
}
