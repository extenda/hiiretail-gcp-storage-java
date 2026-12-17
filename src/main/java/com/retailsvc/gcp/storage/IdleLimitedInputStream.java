package com.retailsvc.gcp.storage;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounds each read by an idle limit: a read that waits longer closes the stream and fails with a
 * retryable {@link GcsClientException}. One check at a time is scheduled on the JDK's shared delay
 * scheduler, so a stream needs no thread of its own.
 */
final class IdleLimitedInputStream extends InputStream {

  @FunctionalInterface
  private interface Read {
    int read() throws IOException;
  }

  private final InputStream in;
  private final Duration limit;
  private final String call;
  private final AtomicBoolean watching = new AtomicBoolean();
  private volatile long deadline;
  private volatile boolean reading;
  private volatile boolean expired;
  private volatile boolean closed;

  /**
   * @param call the request the stream answers, for the timeout message
   */
  IdleLimitedInputStream(InputStream in, Duration limit, String call) {
    this.in = in;
    this.limit = limit;
    this.call = call;
  }

  @Override
  public int read() throws IOException {
    return limited(in::read);
  }

  @Override
  public int read(byte[] buffer, int offset, int length) throws IOException {
    return limited(() -> in.read(buffer, offset, length));
  }

  @Override
  public int available() throws IOException {
    return in.available();
  }

  @Override
  public void close() throws IOException {
    closed = true;
    in.close();
  }

  private int limited(Read read) throws IOException {
    deadline = System.nanoTime() + limit.toNanos();
    reading = true;
    watch(limit.toNanos());
    try {
      var n = read.read();
      if (expired) {
        throw timedOut();
      }
      return n;
    } catch (IOException e) {
      if (expired) {
        throw timedOut();
      }
      throw e;
    } finally {
      reading = false;
    }
  }

  private void watch(long delayNanos) {
    if (watching.compareAndSet(false, true)) {
      schedule(delayNanos);
    }
  }

  private void schedule(long delayNanos) {
    CompletableFuture.delayedExecutor(delayNanos, NANOSECONDS).execute(this::check);
  }

  /** Expires a read past its deadline, waits for the current one, or stops while none runs. */
  private void check() {
    if (closed) {
      return;
    }
    if (!reading) {
      watching.set(false);
      if (reading) {
        watch(Math.max(0, deadline - System.nanoTime()));
      }
      return;
    }
    var left = deadline - System.nanoTime();
    if (left > 0) {
      schedule(left);
      return;
    }
    expired = true;
    try {
      close();
    } catch (IOException _) {
      // The read fails either way.
    }
  }

  private GcsClientException timedOut() {
    return GcsClientException.noResponse(
        "%s read timed out after %s".formatted(call, limit), new TimeoutException());
  }
}
