package com.retailsvc.gcp.storage;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounds each read by an idle limit: a read that waits longer closes the stream and fails with a
 * retryable {@link GcsClientException}. One check at a time is scheduled on the JDK's shared delay
 * scheduler, so a stream needs no thread of its own. Each read costs a clock read and two atomic
 * writes, and allocates nothing.
 */
final class IdleLimitedInputStream extends InputStream {

  /** The {@link #deadline} while no read runs. */
  private static final long IDLE = 0;

  private final InputStream in;
  private final long limitNanos;
  private final Duration limit;
  private final String call;
  private final AtomicBoolean watching = new AtomicBoolean();

  /** The running read's deadline in nanos, or {@link #IDLE}: one value, so one read sees both. */
  private final AtomicLong deadline = new AtomicLong(IDLE);

  private volatile boolean expired;
  private volatile boolean closed;

  /**
   * @param call the request the stream answers, for the timeout message
   */
  IdleLimitedInputStream(InputStream in, Duration limit, String call) {
    this.in = in;
    this.limitNanos = limit.toNanos();
    this.limit = limit;
    this.call = call;
  }

  @Override
  public int read() throws IOException {
    start();
    try {
      return finished(in.read());
    } catch (IOException e) {
      throw failed(e);
    } finally {
      deadline.set(IDLE);
    }
  }

  @Override
  public int read(byte[] buffer, int offset, int length) throws IOException {
    start();
    try {
      return finished(in.read(buffer, offset, length));
    } catch (IOException e) {
      throw failed(e);
    } finally {
      deadline.set(IDLE);
    }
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

  private void start() {
    var end = System.nanoTime() + limitNanos;
    deadline.set(end == IDLE ? end + 1 : end);
    if (!watching.get() && watching.compareAndSet(false, true)) {
      schedule(limitNanos);
    }
  }

  private int finished(int n) {
    if (expired) {
      throw timedOut();
    }
    return n;
  }

  private IOException failed(IOException e) {
    if (expired) {
      throw timedOut();
    }
    return e;
  }

  private void schedule(long delayNanos) {
    CompletableFuture.delayedExecutor(delayNanos, NANOSECONDS).execute(this::check);
  }

  /**
   * Expires a read past its deadline, waits for the current one, or stops while none runs. The
   * expiry swaps out the very deadline it found past, so a read that started since is not touched.
   * After close, a pending check stays queued on the JDK delayer, holding only the closed stream,
   * until it is due: at most the idle limit.
   */
  private void check() {
    if (closed) {
      return;
    }
    var end = deadline.get();
    if (end == IDLE) {
      watching.set(false);
      // A read that started before the flag cleared scheduled no check: cover it.
      end = deadline.get();
      if (end != IDLE && watching.compareAndSet(false, true)) {
        schedule(Math.max(0, end - System.nanoTime()));
      }
      return;
    }
    var left = end - System.nanoTime();
    if (left > 0 || !deadline.compareAndSet(end, IDLE)) {
      schedule(Math.max(0, left));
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
