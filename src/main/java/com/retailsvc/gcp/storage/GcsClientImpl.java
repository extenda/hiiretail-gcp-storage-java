package com.retailsvc.gcp.storage;

import static java.net.HttpURLConnection.HTTP_BAD_REQUEST;
import static java.net.HttpURLConnection.HTTP_MULT_CHOICE;
import static java.net.HttpURLConnection.HTTP_NOT_FOUND;
import static java.net.HttpURLConnection.HTTP_PRECON_FAILED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import com.google.auth.Credentials;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

/** {@link GcsClient} over the GCS JSON API. */
final class GcsClientImpl implements GcsClient {

  private static final String STORAGE = "/storage/v1";
  private static final String IF_GENERATION_MATCH = "ifGenerationMatch";

  /** An {@value #IF_GENERATION_MATCH} value meaning "no object exists here": create only. */
  private static final int ABSENT = 0;

  private static final String CRC32C = "crc32c=";
  private static final int RESUME_INCOMPLETE = 308;

  /** The slowest upload rate a chunk's deadline allows for, on top of the request timeout. */
  private static final int MIN_UPLOAD_BYTES_PER_SECOND = 128 * 1024;

  /** The most of a failed stream's body that goes in the error message. */
  private static final int MAX_REASON_BYTES = 8 * 1024;

  /** Control and format characters, line breaks and spaces, which a reason shows as one space. */
  private static final Pattern UNPRINTABLE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Z}]+");

  /**
   * @param downloads the client for {@link #open}, on HTTP/1.1
   */
  record HttpClients(HttpClient main, HttpClient downloads) {}

  private final HttpClient http;

  /** For {@link #open}: one HTTP/1.1 connection per stream, so an unread stream stalls no other. */
  private final HttpClient downloads;

  private final Credentials credentials;
  private final String endpoint;
  private final Duration timeout;
  private final Duration chunkTimeout;
  private final boolean atomicMove;
  private final Semaphore uploads;
  private final int chunkSize;
  private volatile boolean closed;

  /**
   * @param atomicMove whether the server supports the atomic {@code moveTo}; emulators don't
   * @param maxConcurrency the most uploads {@link #saveAll} runs at once, across calls
   * @param chunkSize the bytes a streamed upload sends per request, a multiple of 256 KiB
   */
  GcsClientImpl(
      HttpClients clients,
      Credentials credentials,
      String endpoint,
      Duration timeout,
      boolean atomicMove,
      int maxConcurrency,
      int chunkSize) {
    this.http = clients.main();
    this.downloads = clients.downloads();
    this.credentials = credentials;
    this.endpoint = endpoint;
    this.timeout = timeout;
    this.chunkTimeout = timeout.plusSeconds(chunkSize / MIN_UPLOAD_BYTES_PER_SECOND);
    this.atomicMove = atomicMove;
    this.uploads = new Semaphore(maxConcurrency);
    this.chunkSize = chunkSize;
  }

  @Override
  public void save(String bucket, String name, byte[] content, String contentType) {
    upload(bucket, name, content, contentType, true);
  }

  @Override
  public void overwrite(String bucket, String name, byte[] content, String contentType) {
    upload(bucket, name, content, contentType, false);
  }

  @Override
  public void save(String bucket, String name, InputStream content, String contentType) {
    upload(bucket, name, content, contentType, true);
  }

  @Override
  public void overwrite(String bucket, String name, InputStream content, String contentType) {
    upload(bucket, name, content, contentType, false);
  }

  @Override
  public Map<String, GcsClientException> saveAll(
      String bucket, Map<String, byte[]> files, String contentType) {
    ensureOpen();
    var names = new ArrayList<String>(files.size());
    var saves = new ArrayList<Callable<Optional<GcsClientException>>>(files.size());
    files.forEach(
        (name, content) -> {
          names.add(name);
          saves.add(() -> saveReporting(bucket, name, content, contentType));
        });
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var results = executor.invokeAll(saves);
      var failures = new LinkedHashMap<String, GcsClientException>();
      for (int i = 0; i < results.size(); i++) {
        var name = names.get(i);
        failure(results.get(i)).ifPresent(e -> failures.put(name, e));
      }
      return failures;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw GcsClientException.noResponse("saveAll interrupted", e);
    }
  }

  private Optional<GcsClientException> saveReporting(
      String bucket, String name, byte[] content, String contentType) throws InterruptedException {
    uploads.acquire();
    try {
      save(bucket, name, content, contentType);
      return Optional.empty();
    } catch (GcsClientException e) {
      return Optional.of(e);
    } finally {
      uploads.release();
    }
  }

  /**
   * A save's reported failure; anything else it threw, such as a programming error, is rethrown.
   */
  private static Optional<GcsClientException> failure(Future<Optional<GcsClientException>> save) {
    if (save.state() == Future.State.FAILED && save.exceptionNow() instanceof RuntimeException e) {
      throw e;
    }
    return save.resultNow();
  }

  @Override
  public Optional<byte[]> load(String bucket, String name) {
    var uri = uri(STORAGE + ref(bucket, name), "alt", "media");
    var response = send(request(uri).GET(), BodyHandlers.ofByteArray());
    if (response.statusCode() == HTTP_NOT_FOUND) {
      return Optional.empty();
    }
    var content = ok(response).body();
    verifyDownload(response, bucket, name, Checksum.crc32cBase64(content));
    return Optional.of(content);
  }

  @Override
  public Optional<InputStream> open(String bucket, String name) {
    var uri = uri(STORAGE + ref(bucket, name), "alt", "media");
    var request = request(uri).GET();
    var deadline = System.nanoTime() + timeout.toNanos();
    var response = send(downloads, request, BodyHandlers.ofInputStream(), timeout);
    if (response.statusCode() == HTTP_NOT_FOUND) {
      discard(response.body());
      return Optional.empty();
    }
    if (response.statusCode() >= HTTP_MULT_CHOICE) {
      throw failure(response, reason(response.body(), deadline));
    }
    var body = new IdleLimitedInputStream(response.body(), timeout, call(response.request()));
    return Optional.of(
        new VerifyingInputStream(body, actual -> verifyDownload(response, bucket, name, actual)));
  }

  private static void verifyDownload(
      HttpResponse<?> response, String bucket, String name, String actual) {
    var stored = storedCrc32c(response);
    if (!actual.equals(stored)) {
      throw new ChecksumMismatchException(
          "crc32c mismatch for gs://%s/%s: stored %s, downloaded %s"
              .formatted(bucket, name, stored, actual),
          response.statusCode());
    }
  }

  @Override
  public boolean delete(String bucket, String name) {
    return delete(uri(STORAGE + ref(bucket, name)));
  }

  @Override
  public void move(String bucket, String from, String to) {
    if (!atomicMove) {
      copyThenDelete(bucket, from, bucket, to);
      return;
    }
    var uri =
        uri(STORAGE + ref(bucket, from) + "/moveTo/o/" + encode(to), IF_GENERATION_MATCH, ABSENT);
    var response = post(uri);
    if (response.statusCode() == HTTP_NOT_FOUND) {
      throw notFound(bucket, from);
    }
    created(response, bucket, to);
  }

  @Override
  public void moveAcrossBuckets(String fromBucket, String from, String toBucket, String to) {
    if (fromBucket.equals(toBucket)) {
      throw new IllegalArgumentException(
          "Both files are in bucket %s; use move(...)".formatted(fromBucket));
    }
    copyThenDelete(fromBucket, from, toBucket, to);
  }

  private void copyThenDelete(String fromBucket, String from, String toBucket, String to) {
    var statUri = uri(STORAGE + ref(fromBucket, from));
    var stat = send(request(statUri).GET(), BodyHandlers.ofString());
    if (stat.statusCode() == HTTP_NOT_FOUND) {
      throw notFound(fromBucket, from);
    }
    var generation = GcsJson.generation(ok(stat).body());
    GcsJson.Rewrite rewrite = null;
    do {
      var uri =
          uri(
              STORAGE + ref(fromBucket, from) + "/rewriteTo" + ref(toBucket, to),
              "sourceGeneration",
              generation,
              IF_GENERATION_MATCH,
              ABSENT,
              "rewriteToken",
              rewrite == null ? null : rewrite.rewriteToken());
      rewrite = GcsJson.rewrite(created(post(uri), toBucket, to).body());
    } while (!rewrite.done());
    // A generation-less id with a generation guard: a changed source fails with 412, not 404.
    var deleteUri = uri(STORAGE + ref(fromBucket, from), IF_GENERATION_MATCH, generation);
    if (!delete(deleteUri)) {
      throw GcsClientException.ofStatus(
          HTTP_NOT_FOUND,
          "Source gs://%s/%s vanished before delete; copied to gs://%s/%s"
              .formatted(fromBucket, from, toBucket, to));
    }
  }

  @Override
  public void close() {
    closed = true;
    var clients = List.of(http, downloads);
    clients.forEach(HttpClient::shutdown);
    try {
      if (!terminated(clients, System.nanoTime() + timeout.toNanos())) {
        clients.forEach(HttpClient::shutdownNow);
      }
    } catch (InterruptedException _) {
      clients.forEach(HttpClient::shutdownNow);
      Thread.currentThread().interrupt();
    }
  }

  /** Waits for every client to finish its calls, all by one deadline in nanos. */
  private static boolean terminated(List<HttpClient> clients, long deadline)
      throws InterruptedException {
    for (var client : clients) {
      if (!client.awaitTermination(Duration.ofNanos(deadline - System.nanoTime()))) {
        return false;
      }
    }
    return true;
  }

  private void upload(
      String bucket, String name, byte[] content, String contentType, boolean createOnly) {
    var metadata = GcsJson.uploadMetadata(name, contentType, Checksum.crc32cBase64(content));
    var boundary = UUID.randomUUID().toString();
    var head =
        """
        --%1$s\r
        Content-Type: application/json; charset=UTF-8\r
        \r
        %2$s\r
        --%1$s\r
        Content-Type: %3$s\r
        \r
        """
            .formatted(
                boundary,
                metadata,
                Objects.requireNonNullElse(contentType, "application/octet-stream"));
    var tail = "\r\n--" + boundary + "--\r\n";
    var request =
        request(uploadUri(bucket, "multipart", createOnly))
            .header("Content-Type", "multipart/related; boundary=" + boundary)
            .POST(
                BodyPublishers.ofByteArrays(
                    List.of(head.getBytes(UTF_8), content, tail.getBytes(UTF_8))));
    created(send(request, BodyHandlers.ofString()), bucket, name);
  }

  /**
   * Uploads through a resumable session, one chunk at a time, and cancels the session on failure.
   * GCS rejects a final chunk whose {@code x-goog-hash} doesn't match the whole file; a server that
   * accepts it anyway, such as an emulator, gets the file deleted.
   */
  private void upload(
      String bucket, String name, InputStream content, String contentType, boolean createOnly) {
    var session = openSession(bucket, name, contentType, createOnly);
    var crc32c = new CRC32C();
    HttpResponse<String> response;
    try {
      response = putChunks(session, content, crc32c, bucket, name);
    } catch (RuntimeException e) {
      cancel(session);
      throw e;
    }
    verifyUpload(response, Checksum.base64(crc32c), bucket, name);
  }

  private void verifyUpload(
      HttpResponse<String> response, String sent, String bucket, String name) {
    var stored = storedObject(response, bucket, name);
    if (stored.crc32c() == null || sent.equals(stored.crc32c())) {
      return;
    }
    var mismatch =
        "crc32c mismatch for gs://%s/%s: sent %s, stored %s"
            .formatted(bucket, name, sent, stored.crc32c());
    try {
      delete(uri(STORAGE + ref(bucket, name), IF_GENERATION_MATCH, stored.generation()));
    } catch (GcsClientException e) {
      var kept =
          new ChecksumMismatchException(
              mismatch + "; deleting the stored file failed: " + e.getMessage(),
              response.statusCode(),
              false);
      kept.addSuppressed(e);
      throw kept;
    }
    throw new ChecksumMismatchException(mismatch, response.statusCode());
  }

  /**
   * The finalized file's metadata. An unreadable body leaves the file stored but unverified, so the
   * error is not retryable; the body stays out of the message.
   */
  private static GcsJson.StoredObject storedObject(
      HttpResponse<String> response, String bucket, String name) {
    try {
      return GcsJson.storedObject(response.body());
    } catch (RuntimeException _) {
      throw new GcsClientException(
          "Unreadable upload response for gs://%s/%s; the file may be stored unverified"
              .formatted(bucket, name),
          response.statusCode(),
          false,
          null);
    }
  }

  private HttpResponse<String> putChunks(
      URI session, InputStream content, CRC32C crc32c, String bucket, String name) {
    var buffer = new byte[chunkSize];
    long offset = 0;
    int length;
    while ((length = read(content, buffer)) == chunkSize) {
      crc32c.update(buffer);
      putChunk(session, buffer, offset);
      offset += length;
    }
    crc32c.update(buffer, 0, length);
    var request =
        chunkRequest(session, buffer, length, offset, offset + length)
            .header("x-goog-hash", CRC32C + Checksum.base64(crc32c));
    var response = send(request, BodyHandlers.ofString(), chunkTimeout);
    if (response.statusCode() == HTTP_BAD_REQUEST && namesHashMismatch(response.body())) {
      throw new ChecksumMismatchException(
          "gs://%s/%s rejected: %s".formatted(bucket, name, response.body()), HTTP_BAD_REQUEST);
    }
    if (response.statusCode() == RESUME_INCOMPLETE) {
      throw incomplete(response, "all %d bytes".formatted(offset + length));
    }
    return created(response, bucket, name);
  }

  private static boolean namesHashMismatch(String body) {
    var lower = body.toLowerCase(Locale.ROOT);
    return lower.contains("crc32c") || lower.contains("md5");
  }

  private void cancel(URI session) {
    try {
      send(request(session).DELETE(), BodyHandlers.discarding());
    } catch (RuntimeException _) {
      // Best effort, never masking the failure: an abandoned session expires on its own.
    }
  }

  private URI openSession(String bucket, String name, String contentType, boolean createOnly) {
    var request =
        request(uploadUri(bucket, "resumable", createOnly))
            .header("Content-Type", "application/json; charset=UTF-8")
            .POST(BodyPublishers.ofString(GcsJson.uploadMetadata(name, contentType, null)));
    var response = created(send(request, BodyHandlers.ofString()), bucket, name);
    var location =
        response
            .headers()
            .firstValue("Location")
            .orElseThrow(() -> GcsClientException.noResponse("No upload session location", null));
    return sessionUri(location, endpoint);
  }

  /**
   * The location as an absolute URI with a host, on the endpoint's scheme: the bearer token goes
   * with it, so an https endpoint never sends it in cleartext. The host may differ, as emulators
   * answer with their own. The location holds the upload_id, so neither it nor a parse error goes
   * in the message.
   */
  static URI sessionUri(String location, String endpoint) {
    try {
      var uri = URI.create(location);
      var scheme = URI.create(endpoint).getScheme();
      if (uri.isAbsolute() && scheme.equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null) {
        return uri;
      }
    } catch (IllegalArgumentException _) {
      // Reported below, like any other invalid location.
    }
    throw GcsClientException.noResponse("Invalid upload session location", null);
  }

  /** Sends a full chunk that doesn't end the upload, and checks GCS persisted all of it. */
  private void putChunk(URI session, byte[] chunk, long offset) {
    var response =
        send(
            chunkRequest(session, chunk, chunk.length, offset, null),
            BodyHandlers.ofString(),
            chunkTimeout);
    if (response.statusCode() != RESUME_INCOMPLETE) {
      ok(response);
    }
    var expected = "bytes=0-" + (offset + chunk.length - 1);
    if (!persisted(response).equals(expected)) {
      throw incomplete(response, expected);
    }
  }

  private static String persisted(HttpResponse<?> response) {
    return response.headers().firstValue("Range").orElse("none");
  }

  /** GCS stored less than it was sent: retrying with the whole file may help. */
  private static GcsClientException incomplete(HttpResponse<?> response, String expected) {
    return new GcsClientException(
        "Upload session persisted %s, expected %s".formatted(persisted(response), expected),
        response.statusCode(),
        true,
        null);
  }

  /**
   * @param total the size of the whole file when this chunk ends the upload, otherwise {@code null}
   */
  private HttpRequest.Builder chunkRequest(
      URI session, byte[] chunk, int length, long offset, Long total) {
    var range = length == 0 ? "*" : offset + "-" + (offset + length - 1);
    return request(session)
        .header("Content-Range", "bytes %s/%s".formatted(range, total == null ? "*" : total))
        .PUT(BodyPublishers.ofByteArray(chunk, 0, length));
  }

  private static int read(InputStream content, byte[] buffer) {
    try {
      return content.readNBytes(buffer, 0, buffer.length);
    } catch (IOException e) {
      throw GcsClientException.noResponse("Reading the content to upload failed", e);
    }
  }

  private URI uploadUri(String bucket, String uploadType, boolean createOnly) {
    return uri(
        "/upload" + STORAGE + "/b/" + encode(bucket) + "/o",
        "uploadType",
        uploadType,
        IF_GENERATION_MATCH,
        createOnly ? ABSENT : null);
  }

  private static GcsClientException notFound(String bucket, String name) {
    return GcsClientException.ofStatus(
        HTTP_NOT_FOUND, "gs://%s/%s not found".formatted(bucket, name));
  }

  private boolean delete(URI uri) {
    var response = send(request(uri).DELETE(), BodyHandlers.ofString());
    if (response.statusCode() == HTTP_NOT_FOUND) {
      return false;
    }
    ok(response);
    return true;
  }

  private HttpResponse<String> post(URI uri) {
    return send(request(uri).POST(BodyPublishers.noBody()), BodyHandlers.ofString());
  }

  /** The crc32c from {@code x-goog-hash}, sent as one comma-separated header or several. */
  private static String storedCrc32c(HttpResponse<?> response) {
    return response.headers().allValues("x-goog-hash").stream()
        .flatMap(value -> Arrays.stream(value.split(",")))
        .map(String::strip)
        .filter(hash -> hash.startsWith(CRC32C))
        .map(hash -> hash.substring(CRC32C.length()))
        .findFirst()
        .orElse(null);
  }

  /** The {@code /b/{bucket}/o/{name}} part of a JSON API path. */
  private static String ref(String bucket, String name) {
    return "/b/" + encode(bucket) + "/o/" + encode(name);
  }

  /** Builds a URI from a path and key/value query pairs, skipping {@code null} values. */
  private URI uri(String path, Object... query) {
    var joiner = new StringJoiner("&", "?", "").setEmptyValue("");
    for (int i = 0; i < query.length; i += 2) {
      if (query[i + 1] != null) {
        joiner.add(query[i] + "=" + encode(String.valueOf(query[i + 1])));
      }
    }
    return URI.create(endpoint + path + joiner);
  }

  /** Percent-encodes a path segment or query value. */
  private static String encode(String value) {
    return URLEncoder.encode(value, UTF_8).replace("+", "%20");
  }

  private void ensureOpen() {
    if (closed) {
      throw GcsClientException.noResponse("Client is closed", null);
    }
  }

  private HttpRequest.Builder request(URI uri) {
    ensureOpen();
    var builder = HttpRequest.newBuilder(uri);
    try {
      credentials
          .getRequestMetadata(uri)
          .forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
    } catch (IOException e) {
      throw GcsClientException.noResponse("Failed to obtain credentials", e);
    }
    return builder;
  }

  /**
   * Sends with one deadline for the whole exchange, as {@code HttpRequest#timeout} does not cover
   * the response body.
   */
  private <T> HttpResponse<T> send(HttpRequest.Builder request, BodyHandler<T> handler) {
    return send(request, handler, timeout);
  }

  private <T> HttpResponse<T> send(
      HttpRequest.Builder request, BodyHandler<T> handler, Duration deadline) {
    return send(http, request, handler, deadline);
  }

  private <T> HttpResponse<T> send(
      HttpClient client, HttpRequest.Builder request, BodyHandler<T> handler, Duration deadline) {
    var built = request.build();
    var call = call(built);
    var response = client.sendAsync(built, handler);
    try {
      return response.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
    } catch (ExecutionException e) {
      throw GcsClientException.noResponse(call + " failed", e.getCause());
    } catch (TimeoutException e) {
      response.cancel(true);
      throw GcsClientException.noResponse(call + " timed out after " + deadline, e);
    } catch (InterruptedException e) {
      response.cancel(true);
      Thread.currentThread().interrupt();
      throw GcsClientException.noResponse(call + " interrupted", e);
    }
  }

  /** Like {@link #ok}, but a failed create-only precondition means the target exists. */
  private static <T> HttpResponse<T> created(HttpResponse<T> response, String bucket, String name) {
    if (response.statusCode() == HTTP_PRECON_FAILED) {
      throw new AlreadyExistsException("gs://%s/%s already exists".formatted(bucket, name));
    }
    return ok(response);
  }

  private static void discard(InputStream body) {
    try {
      body.close();
    } catch (IOException _) {
      // Nothing left to release.
    }
  }

  /**
   * The method and path of a request, without the query: a resumable session's {@code upload_id}
   * grants access to the upload, so it stays out of messages and logs.
   */
  private static String call(HttpRequest request) {
    return request.method() + " " + request.uri().getRawPath();
  }

  private static <T> HttpResponse<T> ok(HttpResponse<T> response) {
    if (response.statusCode() >= HTTP_MULT_CHOICE) {
      throw failure(response, detail(response.body()));
    }
    return response;
  }

  /** The body of a failed response, for its message. */
  private static String detail(Object body) {
    return switch (body) {
      case byte[] bytes -> ": " + new String(bytes, UTF_8);
      case null, default -> ": " + body;
    };
  }

  /**
   * @param detail what the message tells after the status: the body, or nothing
   */
  private static GcsClientException failure(HttpResponse<?> response, String detail) {
    return GcsClientException.ofStatus(
        response.statusCode(),
        "%s returned %d%s".formatted(call(response.request()), response.statusCode(), detail));
  }

  /**
   * The start of a failed stream's body, for its message: at most {@value #MAX_REASON_BYTES} bytes
   * that arrive by the deadline, as a stalled body must not hold the failure back. One timer closes
   * the stream at the deadline, which ends a stalled read. Closes the stream. A cancelled timer
   * stays queued on the JDK delayer, holding only the closed stream, until the deadline: at most
   * the request timeout.
   *
   * @param deadline the call's deadline in {@link System#nanoTime} nanos
   */
  private static String reason(InputStream body, long deadline) {
    var buffer = new byte[MAX_REASON_BYTES];
    var length = 0;
    var closer =
        CompletableFuture.runAsync(
            () -> discard(body),
            CompletableFuture.delayedExecutor(deadline - System.nanoTime(), NANOSECONDS));
    try (body) {
      var n = 0;
      while (n >= 0 && length < buffer.length) {
        n = body.read(buffer, length, buffer.length - length);
        length += Math.max(n, 0);
      }
    } catch (IOException _) {
      // A broken or stalled body: report what arrived.
    } finally {
      closer.cancel(false);
    }
    var reason = printable(buffer, length);
    return reason.isEmpty() ? "" : ": " + reason;
  }

  /**
   * UTF-8 bytes as one printable line: a character cut off at the end is dropped, and runs of
   * control and format characters, line breaks and spaces become one space, so the text can't forge
   * log lines or hide text behind bidi overrides.
   */
  private static String printable(byte[] bytes, int length) {
    var chars = CharBuffer.allocate(length);
    UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
        .decode(ByteBuffer.wrap(bytes, 0, length), chars, false);
    return UNPRINTABLE.matcher(chars.flip()).replaceAll(" ").strip();
  }
}
