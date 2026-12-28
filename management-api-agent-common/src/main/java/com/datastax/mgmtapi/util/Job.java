/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.util;

import com.google.common.annotations.VisibleForTesting;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.cassandra.utils.progress.ProgressEventType;

public class Job {
  public enum JobStatus {
    ERROR,
    COMPLETED,
    WAITING,
    CANCELLED;
  }

  private String jobId;
  private String jobType;
  private volatile JobStatus status;
  private long submitTime;
  private volatile long startTime;
  private volatile long finishedTime;
  private volatile Throwable error;

  // Set when the job sits in the JobExecutor queue, cleared when it starts running
  private boolean queued;
  private volatile boolean cancelRequested;
  // Stops the running operation; called repeatedly until the job finishes. Null if the running
  // operation can't be cancelled.
  private volatile Runnable canceller;

  public static final class StatusChange {
    private final ProgressEventType status;
    private final long changeTime;

    private final String message;

    public StatusChange(ProgressEventType type, String message) {
      changeTime = System.currentTimeMillis();
      status = type;
      this.message = message;
    }

    public ProgressEventType getStatus() {
      return status;
    }

    public long getChangeTime() {
      return changeTime;
    }

    public String getMessage() {
      return message;
    }
  }

  private final CopyOnWriteArrayList<StatusChange> statusChanges;

  public Job(String jobType, String jobId) {
    this.jobType = jobType;
    this.jobId = jobId;
    submitTime = System.currentTimeMillis();
    status = JobStatus.WAITING;
    statusChanges = new CopyOnWriteArrayList<>();
  }

  @VisibleForTesting
  // This method is only for testing purposes
  public void setJobId(String jobId) {
    this.jobId = jobId;
  }

  public String getJobId() {
    return jobId;
  }

  public String getJobType() {
    return jobType;
  }

  public JobStatus getStatus() {
    return status;
  }

  public void setStatus(JobStatus status) {
    this.status = status;
  }

  public void setStatusChange(ProgressEventType type, String message) {
    statusChanges.add(new StatusChange(type, message));
  }

  public List<StatusChange> getStatusChanges() {
    return new ArrayList<>(statusChanges);
  }

  public long getSubmitTime() {
    return submitTime;
  }

  public long getStartTime() {
    return startTime;
  }

  public long getFinishedTime() {
    return finishedTime;
  }

  public void setFinishedTime(long finishedTime) {
    this.finishedTime = finishedTime;
  }

  public Throwable getError() {
    return error;
  }

  public void setError(Throwable error) {
    this.error = error;
  }

  public void setStartTime(long startTime) {
    this.startTime = startTime;
  }

  public boolean isCancelRequested() {
    return cancelRequested;
  }

  public Runnable getCanceller() {
    return canceller;
  }

  public void setCanceller(Runnable canceller) {
    this.canceller = canceller;
  }

  synchronized void markQueued() {
    queued = true;
  }

  /**
   * Moves a queued job to running state.
   *
   * @return false if the job was cancelled while it was still queued and must not run
   */
  synchronized boolean markStarted() {
    queued = false;
    if (cancelRequested) {
      return false;
    }
    startTime = System.currentTimeMillis();
    return true;
  }

  /** Requests cancellation of the job, if it is still queued or its running operation allows it. */
  synchronized JobExecutor.CancelResult requestCancel() {
    if (status != JobStatus.WAITING) {
      return JobExecutor.CancelResult.ALREADY_FINISHED;
    }
    if (queued) {
      cancelRequested = true;
      return JobExecutor.CancelResult.CANCELLED;
    }
    if (canceller == null) {
      return JobExecutor.CancelResult.NOT_CANCELLABLE;
    }
    cancelRequested = true;
    return JobExecutor.CancelResult.CANCEL_REQUESTED;
  }
}
