package com.hhst.dydownloader.downloader;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class Http {
  private static final int IO_BUFFER_SIZE = 64 * 1024;
  private static final int PARALLEL_THREADS = 4;
  private static final long PARALLEL_MIN_BYTES = 1024L * 1024L;
  private final OkHttpClient client;
  private final PlatformRequestContext requestContext;
  private final CancelSignal cancelSignal;

  public Http(OkHttpClient client, PlatformRequestContext requestContext) {
    this(client, requestContext, null);
  }

  public Http(
      OkHttpClient client, PlatformRequestContext requestContext, CancelSignal cancelSignal) {
    this.client = client;
    this.requestContext =
        requestContext == null
            ? new PlatformRequestContext("", "", "", java.util.List.of())
            : requestContext;
    this.cancelSignal = cancelSignal;
  }

  /** Cancels every in-flight request (probe, single stream or all range connections) at once. */
  public static final class CancelSignal {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final Set<Call> calls = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public void cancel() {
      if (cancelled.compareAndSet(false, true)) {
        for (Call call : calls) {
          call.cancel();
        }
      }
    }

    public boolean isCancelled() {
      return cancelled.get();
    }

    void register(Call call) {
      if (cancelled.get()) {
        call.cancel();
        return;
      }
      calls.add(call);
      if (cancelled.get()) {
        call.cancel();
      }
    }

    void unregister(Call call) {
      calls.remove(call);
    }
  }

  private static byte[] readHeader(File file, int length) throws IOException {
    byte[] buffer = new byte[length];
    try (InputStream inputStream = new FileInputStream(file)) {
      int read = inputStream.read(buffer);
      if (read <= 0) {
        return new byte[0];
      }
      if (read == length) {
        return buffer;
      }
      byte[] exact = new byte[read];
      System.arraycopy(buffer, 0, exact, 0, read);
      return exact;
    }
  }

  private static boolean startsWith(byte[] value, byte... prefix) {
    if (value.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (value[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  public File download(
      String url, File outputFile, ProgressCallback callback, ExpectedContent expectedContent)
      throws IOException {
    try {
      return downloadToFile(url, outputFile, callback, expectedContent);
    } finally {
      File partial = new File(outputFile.getAbsolutePath() + ".part");
      if (partial.exists()) partial.delete();
    }
  }

  private File downloadToFile(
      String url, File outputFile, ProgressCallback callback, ExpectedContent expectedContent)
      throws IOException {
    if (outputFile.getParentFile() != null) {
      outputFile.getParentFile().mkdirs();
    }
    checkCancelled();

    // Segmented downloading is only used for videos; images stay on the original single GET
    // without any range probe.
    if (expectedContent != ExpectedContent.VIDEO) {
      return downloadSingle(url, outputFile, callback, expectedContent);
    }

    // Probe with a 1-byte range: servers that support byte ranges answer 206 and let us split
    // the transfer across several connections; others ignore it and return the full body (200).
    boolean rangeSupported = false;
    long totalBytes = -1;
    Response probe = null;
    try {
      Request.Builder probeBuilder =
          new Request.Builder().url(url).get().header("Range", "bytes=0-0");
      applyHeaders(probeBuilder, url);
      Call probeCall = client.newCall(probeBuilder.build());
      if (cancelSignal != null) {
        cancelSignal.register(probeCall);
      }
      try {
        probe = probeCall.execute();
      } finally {
        if (cancelSignal != null) {
          cancelSignal.unregister(probeCall);
        }
      }
      if (probe.isSuccessful()) {
        validateResponseHeaders(probe, expectedContent);
        if (probe.code() == 206) {
          rangeSupported = true;
          totalBytes = parseContentRangeTotal(probe.header("Content-Range"));
        } else {
          // The server ignored Range and sent the whole file: reuse this response as-is.
          consumeFullResponse(probe, outputFile, callback, expectedContent);
          return outputFile;
        }
      } else {
        // Range probe was rejected (some CDNs dislike Range on certain URLs): fall back to a
        // plain single-connection download, which reports the real status if it also fails.
        rangeSupported = false;
        totalBytes = -1;
      }
    } finally {
      if (probe != null) {
        probe.close();
      }
    }
    checkCancelled();

    boolean canParallel =
        rangeSupported
            && expectedContent == ExpectedContent.VIDEO
            && totalBytes >= PARALLEL_MIN_BYTES;
    // Images never reach this point (handled above); videos may still fall back to single GET.
    if (canParallel) {
      final int[] lastParallelPercent = {-1};
      ProgressCallback parallelCallback =
          callback == null
              ? null
              : (p, downloaded, total) -> {
                if (p > lastParallelPercent[0]) {
                  lastParallelPercent[0] = p;
                }
                callback.onProgress(p, downloaded, total);
              };
      try {
        downloadParallel(url, outputFile, totalBytes, parallelCallback);
        return finalizeOutput(outputFile, callback, expectedContent);
      } catch (IOException parallelError) {
        File partial = new File(outputFile.getAbsolutePath() + ".part");
        if (partial.exists()) partial.delete();
        if (isCancelled()) {
          throw parallelError;
        }
        // Never let the fallback make the reported progress jump backwards.
        int floor = Math.max(0, lastParallelPercent[0]);
        ProgressCallback fallbackCallback =
            callback == null
                ? null
                : (p, downloaded, total) ->
                    callback.onProgress(Math.max(p, floor), downloaded, total);
        return downloadSingle(url, outputFile, fallbackCallback, expectedContent);
      }
    }
    return downloadSingle(url, outputFile, callback, expectedContent);
  }

  private File downloadSingle(
      String url, File outputFile, ProgressCallback callback, ExpectedContent expectedContent)
      throws IOException {
    checkCancelled();
    Request.Builder requestBuilder = new Request.Builder().url(url).get();
    applyHeaders(requestBuilder, url);
    Call call = client.newCall(requestBuilder.build());
    if (cancelSignal != null) {
      cancelSignal.register(call);
    }
    try (Response response = call.execute()) {
      consumeFullResponse(response, outputFile, callback, expectedContent);
    } finally {
      if (cancelSignal != null) {
        cancelSignal.unregister(call);
      }
    }
    return outputFile;
  }

  private void consumeFullResponse(
      Response response, File outputFile, ProgressCallback callback, ExpectedContent expectedContent)
      throws IOException {
    if (!response.isSuccessful()) {
      throw new IOException("Download failed: " + response.code());
    }
    if (response.body() == null) {
      throw new IOException("Download failed: empty body");
    }
    validateResponseHeaders(response, expectedContent);

    long totalBytes = response.body().contentLength();
    long downloadedBytes = 0;

    File tmpFile = new File(outputFile.getAbsolutePath() + ".part");
    if (tmpFile.exists()) {
      tmpFile.delete();
    }

    if (callback != null && totalBytes > 0) {
      callback.onProgress(0, 0, totalBytes);
    }

    try (InputStream input = response.body().byteStream();
        OutputStream output =
            new BufferedOutputStream(new FileOutputStream(tmpFile), IO_BUFFER_SIZE)) {

      byte[] buffer = new byte[IO_BUFFER_SIZE];
      int bytesRead;
      int lastReportedProgress = -1;
      long nextUnknownReportBytes = 1L;

      while ((bytesRead = input.read(buffer)) != -1) {
        checkCancelled();
        output.write(buffer, 0, bytesRead);
        downloadedBytes += bytesRead;

        if (callback != null && totalBytes > 0) {
          int progress = (int) ((downloadedBytes * 100) / totalBytes);
          if (progress <= 0 && downloadedBytes > 0) {
            progress = 1;
          }
          if (progress != lastReportedProgress) {
            lastReportedProgress = progress;
            callback.onProgress(progress, downloadedBytes, totalBytes);
          }
        } else if (callback != null && downloadedBytes >= nextUnknownReportBytes) {
          nextUnknownReportBytes = downloadedBytes + IO_BUFFER_SIZE;
          callback.onProgress(1, downloadedBytes, totalBytes);
        }
      }
      output.flush();
    }

    finalizeOutput(outputFile, callback, expectedContent);
  }

  private File finalizeOutput(
      File outputFile, ProgressCallback callback, ExpectedContent expectedContent)
      throws IOException {
    File tmpFile = new File(outputFile.getAbsolutePath() + ".part");
    if (!tmpFile.exists()) {
      throw new IOException("Download failed: temp file missing");
    }
    if (outputFile.exists()) {
      outputFile.delete();
    }
    if (!tmpFile.renameTo(outputFile)) {
      throw new IOException("Download failed: cannot rename temp file");
    }
    try {
      validateFileSignature(outputFile, expectedContent);
    } catch (IOException e) {
      // Do not leave a corrupt file at the final path when validation fails.
      outputFile.delete();
      throw e;
    }

    if (callback != null) {
      callback.onProgress(100, outputFile.length(), outputFile.length());
    }
    return outputFile;
  }

  private void downloadParallel(
      String url, File outputFile, long totalBytes, ProgressCallback callback) throws IOException {
    checkCancelled();
    File tmpFile = new File(outputFile.getAbsolutePath() + ".part");
    if (tmpFile.exists()) {
      tmpFile.delete();
    }
    try (RandomAccessFile raf = new RandomAccessFile(tmpFile, "rw")) {
      raf.setLength(totalBytes);
    }

    if (callback != null) {
      callback.onProgress(0, 0, totalBytes);
    }

    long chunkSize = (totalBytes + PARALLEL_THREADS - 1) / PARALLEL_THREADS;
    AtomicLong downloaded = new AtomicLong(0L);
    Object progressLock = new Object();
    int[] lastPercent = {-1};
    List<Call> activeCalls = Collections.synchronizedList(new ArrayList<>());

    ExecutorService pool =
        Executors.newFixedThreadPool(
            PARALLEL_THREADS,
            r -> {
              Thread t = new Thread(r, "dy-range-dl");
              t.setDaemon(true);
              return t;
            });
    List<Future<?>> futures = new ArrayList<>(PARALLEL_THREADS);
    try {
      for (int i = 0; i < PARALLEL_THREADS; i++) {
        long start = i * chunkSize;
        if (start >= totalBytes) {
          break;
        }
        long end = Math.min(totalBytes - 1, start + chunkSize - 1);
        futures.add(
            pool.submit(
                () -> {
                  downloadRange(
                      url,
                      start,
                      end,
                      tmpFile,
                      totalBytes,
                      downloaded,
                      callback,
                      progressLock,
                      lastPercent,
                      activeCalls);
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        try {
          future.get();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Download interrupted", e);
        } catch (ExecutionException e) {
          Throwable cause = e.getCause();
          if (cause instanceof IOException) {
            throw (IOException) cause;
          }
          throw new IOException("Range download failed", cause);
        }
      }
    } catch (IOException e) {
      synchronized (activeCalls) {
        for (Call call : activeCalls) {
          call.cancel();
        }
      }
      throw e;
    } finally {
      pool.shutdownNow();
    }

    if (tmpFile.length() != totalBytes) {
      throw new IOException("Download incomplete");
    }
  }

  private void downloadRange(
      String url,
      long start,
      long end,
      File tmpFile,
      long totalBytes,
      AtomicLong downloaded,
      ProgressCallback callback,
      Object progressLock,
      int[] lastPercent,
      List<Call> activeCalls)
      throws IOException {
    IOException lastError = null;
    for (int attempt = 0; attempt < 2; attempt++) {
      checkCancelled();
      long attemptBytes = 0;
      Call call = null;
      try {
        Request.Builder requestBuilder =
            new Request.Builder()
                .url(url)
                .get()
                .header("Range", "bytes=" + start + "-" + end);
        applyHeaders(requestBuilder, url);
        call = client.newCall(requestBuilder.build());
        activeCalls.add(call);
        if (cancelSignal != null) {
          cancelSignal.register(call);
        }
        try (Response response = call.execute()) {
          if (response.code() != 206 || response.body() == null) {
            throw new IOException("Range download failed: " + response.code());
          }
          if (!contentRangeStartsAt(response.header("Content-Range"), start)) {
            throw new IOException("Unexpected Content-Range");
          }
          try (RandomAccessFile raf = new RandomAccessFile(tmpFile, "rw")) {
            raf.seek(start);
            byte[] buffer = new byte[IO_BUFFER_SIZE];
            InputStream input = response.body().byteStream();
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
              checkCancelled();
              raf.write(buffer, 0, bytesRead);
              attemptBytes += bytesRead;
              long totalRead = downloaded.addAndGet(bytesRead);
              reportRangeProgress(callback, totalRead, totalBytes, progressLock, lastPercent);
            }
          }
        }
        if (attemptBytes != end - start + 1) {
          throw new IOException("Range length mismatch");
        }
        return;
      } catch (IOException e) {
        if (isCancelled()) {
          throw e;
        }
        lastError = e;
        if (attemptBytes > 0) {
          downloaded.addAndGet(-attemptBytes);
        }
      } finally {
        if (call != null) {
          activeCalls.remove(call);
          if (cancelSignal != null) {
            cancelSignal.unregister(call);
          }
        }
      }
    }
    if (lastError != null) {
      throw lastError;
    }
    throw new IOException("Range download failed");
  }

  private void checkCancelled() throws IOException {
    if (cancelSignal != null && cancelSignal.isCancelled()) {
      throw new IOException("Download cancelled");
    }
  }

  private boolean isCancelled() {
    return cancelSignal != null && cancelSignal.isCancelled();
  }

  private static void reportRangeProgress(
      ProgressCallback callback,
      long downloaded,
      long totalBytes,
      Object progressLock,
      int[] lastPercent) {
    if (callback == null || totalBytes <= 0) {
      return;
    }
    int percent = (int) ((downloaded * 100) / totalBytes);
    if (percent > 100) {
      percent = 100;
    }
    if (percent < 1 && downloaded > 0) {
      percent = 1;
    }
    synchronized (progressLock) {
      if (percent > lastPercent[0]) {
        lastPercent[0] = percent;
        callback.onProgress(percent, Math.min(downloaded, totalBytes), totalBytes);
      }
    }
  }

  private static long parseContentRangeTotal(String header) {
    if (header == null) {
      return -1;
    }
    int slash = header.lastIndexOf('/');
    if (slash < 0 || slash == header.length() - 1) {
      return -1;
    }
    String total = header.substring(slash + 1).trim();
    if ("*".equals(total)) {
      return -1;
    }
    try {
      return Long.parseLong(total);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static boolean contentRangeStartsAt(String header, long start) {
    if (header == null) {
      return false;
    }
    String value = header.trim();
    if (!value.toLowerCase(Locale.ROOT).startsWith("bytes ")) {
      return false;
    }
    String range = value.substring(6).trim();
    int dash = range.indexOf('-');
    if (dash <= 0) {
      return false;
    }
    try {
      return Long.parseLong(range.substring(0, dash).trim()) == start;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private void applyHeaders(Request.Builder rb, String url) {
    if (!requestContext.userAgent().isEmpty()) {
      rb.header("User-Agent", requestContext.userAgent());
    }
    if (!requestContext.referer().isEmpty()) {
      rb.header("Referer", requestContext.referer());
    }
    if (requestContext.shouldAttachCookie(url)) {
      rb.header("Cookie", requestContext.cookie());
    }
    // Avoid transparent gzip which may hide Content-Length.
    rb.header("Accept-Encoding", "identity");
  }

  private void validateResponseHeaders(Response response, ExpectedContent expectedContent)
      throws IOException {
    if (expectedContent == null) {
      return;
    }
    String contentType = response.header("Content-Type", "");
    if (!expectedContent.isCompatibleContentType(contentType)) {
      throw new IOException("Unexpected content type: " + contentType);
    }
  }

  private void validateFileSignature(File file, ExpectedContent expectedContent)
      throws IOException {
    if (expectedContent == null) {
      return;
    }
    if (!expectedContent.matchesSignature(file)) {
      throw new IOException("Unexpected file signature");
    }
  }

  public enum ExpectedContent {
    IMAGE {
      @Override
      boolean isCompatibleContentType(String contentType) {
        return isBinaryType(contentType, "image/");
      }

      @Override
      boolean matchesSignature(File file) throws IOException {
        byte[] header = readHeader(file, 12);
        return startsWith(header, (byte) 0xFF, (byte) 0xD8, (byte) 0xFF)
            || startsWith(header, (byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47)
            || startsWith(header, (byte) 0x47, (byte) 0x49, (byte) 0x46, (byte) 0x38)
            || (startsWith(header, (byte) 0x52, (byte) 0x49, (byte) 0x46, (byte) 0x46)
                && header.length >= 12
                && header[8] == 0x57
                && header[9] == 0x45
                && header[10] == 0x42
                && header[11] == 0x50);
      }
    },
    VIDEO {
      @Override
      boolean isCompatibleContentType(String contentType) {
        return isBinaryType(contentType, "video/");
      }

      @Override
      boolean matchesSignature(File file) throws IOException {
        byte[] header = readHeader(file, 16);
        return header.length >= 8
            && header[4] == 0x66
            && header[5] == 0x74
            && header[6] == 0x79
            && header[7] == 0x70;
      }
    };

    static boolean isBinaryType(String contentType, String expectedPrefix) {
      if (contentType == null || contentType.isBlank()) {
        return true;
      }
      String normalized = contentType.toLowerCase(Locale.ROOT);
      if (normalized.startsWith(expectedPrefix)) {
        return true;
      }
      if (normalized.startsWith("text/")
          || normalized.contains("json")
          || normalized.contains("html")
          || normalized.contains("xml")) {
        return false;
      }
      return normalized.startsWith("application/octet-stream");
    }

    abstract boolean isCompatibleContentType(String contentType);

    abstract boolean matchesSignature(File file) throws IOException;
  }

  public interface ProgressCallback {
    void onProgress(int progress, long downloaded, long total);
  }
}
