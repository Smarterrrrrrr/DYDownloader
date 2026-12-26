package com.hhst.dydownloader.manager;

import com.hhst.dydownloader.downloader.Http;
import com.hhst.dydownloader.model.ResourceItem;
import java.util.UUID;

public class DownloadTask {
  private final String taskId;
  private final ResourceItem resourceItem;
  private final long createdAt;
  private volatile Status status;
  private volatile int progress;
  private volatile long totalBytes;
  private volatile String error;
  private final Http.CancelSignal cancelSignal = new Http.CancelSignal();

  public DownloadTask(ResourceItem resourceItem) {
    this(resolveTaskId(resourceItem), resourceItem, System.currentTimeMillis());
  }

  public DownloadTask(ResourceItem resourceItem, long createdAt) {
    this(resolveTaskId(resourceItem), resourceItem, createdAt);
  }

  public DownloadTask(String taskId, ResourceItem resourceItem, long createdAt) {
    this.taskId = taskId;
    this.resourceItem = resourceItem;
    this.createdAt = createdAt;
    this.status = Status.QUEUED;
    this.progress = 0;
  }

  private static String resolveTaskId(ResourceItem resourceItem) {
    String resourceKey = resourceItem != null ? resourceItem.key() : "";
    return resourceKey.isBlank()
        ? UUID.randomUUID().toString()
        : resourceKey;
  }

  public DownloadTask copy() {
    DownloadTask copy = new DownloadTask(taskId, resourceItem, createdAt);
    copy.status = status;
    copy.progress = progress;
    copy.totalBytes = totalBytes;
    copy.error = error;
    return copy;
  }

  public ResourceItem getResourceItem() {
    return resourceItem;
  }

  public Status getStatus() {
    return status;
  }

  public void setStatus(Status status) {
    this.status = status;
  }

  public int getProgress() {
    return progress;
  }

  public void setProgress(int progress) {
    this.progress = progress;
  }

  public long getTotalBytes() {
    return totalBytes;
  }

  public void setTotalBytes(long totalBytes) {
    this.totalBytes = totalBytes;
  }

  public Http.CancelSignal cancelSignal() {
    return cancelSignal;
  }

  public void cancel() {
    cancelSignal.cancel();
  }

  public boolean isCancelled() {
    return cancelSignal.isCancelled();
  }

  public String getError() {
    return error;
  }

  public void setError(String error) {
    this.error = error;
  }

  public String getKey() {
    return taskId;
  }

  public String getResourceKey() {
    return resourceItem.key();
  }

  public long getCreatedAt() {
    return createdAt;
  }

  public enum Status {
    QUEUED,
    DOWNLOADING,
    COMPLETED,
    FAILED
  }
}
