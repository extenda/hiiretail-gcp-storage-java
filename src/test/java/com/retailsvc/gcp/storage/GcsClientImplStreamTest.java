package com.retailsvc.gcp.storage;

import static com.retailsvc.gcp.storage.StubServer.delayed;
import static com.retailsvc.gcp.storage.StubServer.respond;
import static com.retailsvc.gcp.storage.StubServer.stallBody;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.entry;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.retailsvc.gcp.storage.StubServer.Recorded;
import com.retailsvc.gcp.storage.StubServer.Responder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class GcsClientImplStreamTest {

  private static final int CHUNK = 256 * 1024;
  private static final String HELLO_HASH = "crc32c=mnG7TA==";
  private static final byte[] HELLO = "hello".getBytes(UTF_8);

  private final StubServer server = new StubServer();
  private final GcsClient client = client(Duration.ofSeconds(5));

  @AfterEach
  void tearDown() {
    client.close();
    server.close();
  }

  private GcsClient client(Duration timeout) {
    return client(
        HttpClient.newHttpClient(),
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
        timeout);
  }

  private GcsClient client(HttpClient http, HttpClient downloads, Duration timeout) {
    return new GcsClientImpl(
        new GcsClientImpl.HttpClients(http, downloads),
        GoogleCredentials.create(new AccessToken("t", null)),
        server.url(),
        timeout,
        true,
        16,
        CHUNK);
  }

  private Responder session() {
    return respond(200, "", "Location", server.url() + "/session?upload_id=1");
  }

  private static Responder persisted(long bytes) {
    return respond(308, "", "Range", "bytes=0-" + (bytes - 1));
  }

  private static Responder finalized(byte[] content) {
    return respond(
        200, "{\"generation\":\"5\",\"crc32c\":\"%s\"}".formatted(Checksum.crc32cBase64(content)));
  }

  private static byte[] content(int size) {
    var content = new byte[size];
    Arrays.fill(content, (byte) 'x');
    return content;
  }

  private static InputStream stream(byte[] content) {
    return new ByteArrayInputStream(content);
  }

  private static Map<String, String> query(Recorded request) {
    return Arrays.stream(request.uri().getRawQuery().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(Collectors.toMap(kv -> kv[0], kv -> kv[1]));
  }

  private Recorded request(int index) {
    return server.requests().get(index);
  }

  private void assertChunk(int index, String range, int size) {
    var chunk = request(index);
    assertThat(chunk.method()).isEqualTo("PUT");
    assertThat(chunk.uri().getRawPath()).isEqualTo("/session");
    assertThat(chunk.headers().getFirst("Content-Range")).isEqualTo(range);
    assertThat(chunk.body()).hasSize(size);
  }

  private void assertCancelled() {
    assertThat(server.requests().getLast().method()).isEqualTo("DELETE");
    assertThat(server.requests().getLast().uri().getRawPath()).isEqualTo("/session");
  }

  @Test
  void saveSendsChunksThroughCreateOnlySessionWithShortLastChunk() {
    var content = content(2 * CHUNK + 10);
    server.enqueue(session(), persisted(CHUNK), persisted(2L * CHUNK), finalized(content));

    client.save("b", "dir/o", stream(content), "text/plain");

    var open = request(0);
    assertThat(open.method()).isEqualTo("POST");
    assertThat(open.uri().getRawPath()).isEqualTo("/upload/storage/v1/b/b/o");
    assertThat(query(open))
        .containsOnly(entry("uploadType", "resumable"), entry("ifGenerationMatch", "0"));
    assertThat(new String(open.body(), UTF_8))
        .isEqualTo("{\"name\":\"dir/o\",\"contentType\":\"text/plain\"}");
    assertChunk(1, "bytes 0-262143/*", CHUNK);
    assertChunk(2, "bytes 262144-524287/*", CHUNK);
    assertChunk(3, "bytes 524288-524297/524298", 10);
    assertThat(request(3).headers().getFirst("x-goog-hash"))
        .isEqualTo("crc32c=" + Checksum.crc32cBase64(content));
    assertThat(server.requests()).hasSize(4);
  }

  @Test
  void contentOfExactlyOneChunkEndsWithEmptyFinalRequest() {
    var content = content(CHUNK);
    server.enqueue(session(), persisted(CHUNK), finalized(content));

    client.overwrite("b", "o", stream(content), null);

    assertThat(query(request(0))).containsOnly(entry("uploadType", "resumable"));
    assertChunk(1, "bytes 0-262143/*", CHUNK);
    assertChunk(2, "bytes */262144", 0);
  }

  @Test
  void emptyStreamCreatesEmptyFile() {
    server.enqueue(session(), finalized(new byte[0]));

    client.save("b", "o", stream(new byte[0]), null);

    assertChunk(1, "bytes */0", 0);
    assertThat(request(1).headers().getFirst("x-goog-hash")).isEqualTo("crc32c=AAAAAA==");
  }

  @Test
  void chunkDeadlineAllowsForTheChunkSize() {
    var content = content(10);
    server.enqueue(session(), delayed(Duration.ofMillis(600), finalized(content)));

    try (var impatient = client(Duration.ofMillis(500))) {
      impatient.save("b", "o", stream(content), null);
    }
    assertThat(server.requests()).hasSize(2);
  }

  @Test
  void saveOfExistingFileThrowsAlreadyExistsBeforeSendingContent() {
    server.enqueue(respond(412, "{}"));

    var hello = stream(HELLO);

    assertThatExceptionOfType(AlreadyExistsException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null));
    assertThat(server.requests()).hasSize(1);
  }

  @Test
  void failedChunkCancelsSession() {
    server.enqueue(session(), respond(503, "{}"), respond(499, ""));

    var twoChunks = stream(content(CHUNK + 1));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", twoChunks, null))
        .satisfies(e -> assertThat(e.status()).isEqualTo(503))
        .satisfies(e -> assertThat(e.retryable()).isTrue());
    assertThat(server.requests()).hasSize(3);
    assertCancelled();
  }

  @Test
  void sessionErrorMessageLeavesOutUploadId() {
    server.enqueue(session(), respond(503, "{}"), respond(499, ""));

    var hello = stream(HELLO);

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .withMessageStartingWith("PUT /session returned 503")
        .withMessageNotContaining("upload_id");
  }

  @Test
  void incompleteFinalChunkFailsRetryablyAndCancelsSession() {
    server.enqueue(session(), respond(308, "", "Range", "bytes=0-2"), respond(499, ""));

    var hello = stream(HELLO);

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .satisfies(e -> assertThat(e.status()).isEqualTo(308))
        .satisfies(e -> assertThat(e.retryable()).isTrue());
    assertCancelled();
  }

  @Test
  void partlyPersistedChunkFailsRetryablyAndCancelsSession() {
    server.enqueue(session(), persisted(CHUNK / 2), respond(499, ""));

    var twoChunks = stream(content(CHUNK + 1));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", twoChunks, null))
        .satisfies(e -> assertThat(e.retryable()).isTrue());
    assertCancelled();
  }

  @Test
  void unreadableStreamKeepsCauseAndCancelsSession() {
    var failure = new IOException("disk gone");
    var broken =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw failure;
          }
        };
    server.enqueue(session(), respond(499, ""));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", broken, null))
        .withCause(failure);
    assertThat(server.requests()).hasSize(2);
    assertCancelled();
  }

  @Test
  void finalChunkRejectedByGcsThrowsChecksumMismatch() {
    server.enqueue(session(), respond(400, "{\"error\":\"crc32c mismatch\"}"), respond(499, ""));

    var hello = stream(HELLO);

    assertThatExceptionOfType(ChecksumMismatchException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .satisfies(e -> assertThat(e.status()).isEqualTo(400));
    assertCancelled();
  }

  @Test
  void otherBadRequestOnFinalChunkIsNotAMismatch() {
    server.enqueue(session(), respond(400, "{\"error\":\"invalid range\"}"), respond(499, ""));

    var hello = stream(HELLO);

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .isNotInstanceOf(ChecksumMismatchException.class)
        .satisfies(e -> assertThat(e.status()).isEqualTo(400))
        .satisfies(e -> assertThat(e.retryable()).isFalse());
    assertCancelled();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://bad host/session?upload_id=1",
        "/session?upload_id=1",
        "ftp://host/session?upload_id=1",
        "https://host/session?upload_id=1",
        "http:session?upload_id=1"
      })
  void invalidSessionLocationIsReportedWithoutIt(String location) {
    server.enqueue(respond(200, "", "Location", location));

    var hello = stream(HELLO);

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .withMessage("Invalid upload session location")
        .withNoCause();
    assertThat(server.requests()).hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({
    "https://storage.googleapis.com, https://storage.googleapis.com/upload?upload_id=1",
    "http://localhost:9023, http://0.0.0.0:9023/upload?upload_id=1"
  })
  void sessionLocationOnTheEndpointSchemeIsAccepted(String endpoint, String location) {
    assertThat(GcsClientImpl.sessionUri(location, endpoint)).isEqualTo(URI.create(location));
  }

  @Test
  void cleartextSessionLocationFromAnHttpsEndpointIsRejected() {
    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(
            () ->
                GcsClientImpl.sessionUri(
                    "http://storage.googleapis.com/upload?upload_id=1",
                    GcsClientFactory.GCS_ENDPOINT))
        .withMessage("Invalid upload session location")
        .withNoCause();
  }

  @Test
  void failingCancelKeepsTheOriginalFailure() {
    var cancelRefused = new AtomicBoolean();
    var credentials =
        new GoogleCredentials(
            GoogleCredentials.newBuilder().setAccessToken(new AccessToken("t", null))) {
          @Override
          public Map<String, List<String>> getRequestMetadata(URI uri) throws IOException {
            if (server.requests().size() >= 2) {
              cancelRefused.set(true);
              throw new IllegalStateException("no token");
            }
            return super.getRequestMetadata(uri);
          }
        };
    server.enqueue(session(), respond(503, "{}"));
    var hello = stream(HELLO);

    try (var failingCancel =
        new GcsClientImpl(
            new GcsClientImpl.HttpClients(HttpClient.newHttpClient(), HttpClient.newHttpClient()),
            credentials,
            server.url(),
            Duration.ofSeconds(5),
            true,
            16,
            CHUNK)) {
      assertThatExceptionOfType(GcsClientException.class)
          .isThrownBy(() -> failingCancel.save("b", "o", hello, null))
          .satisfies(e -> assertThat(e.status()).isEqualTo(503));
    }
    assertThat(cancelRefused).isTrue();
    assertThat(server.requests()).hasSize(2);
  }

  @ParameterizedTest
  @ValueSource(strings = {"not json", "{}", "[]", "{\"generation\":\"x\"}"})
  void unreadableFinalResponseFailsNotRetryablyWithoutTheBody(String body) {
    server.enqueue(session(), respond(200, body));

    var hello = stream(HELLO);

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .withMessage("Unreadable upload response for gs://b/o; the file may be stored unverified")
        .satisfies(e -> assertThat(e.status()).isEqualTo(200))
        .satisfies(e -> assertThat(e.retryable()).isFalse());
    assertThat(server.requests()).hasSize(2);
  }

  @Test
  void finalizedFileWithoutCrc32cIsKept() {
    server.enqueue(session(), respond(200, "{\"generation\":\"5\"}"));

    client.save("b", "o", stream(HELLO), null);

    assertThat(server.requests()).hasSize(2);
  }

  @Test
  void mismatchingFinalizedFileIsDeleted() {
    server.enqueue(session(), finalized("other".getBytes(UTF_8)), respond(204, ""));

    var hello = stream(HELLO);

    assertThatExceptionOfType(ChecksumMismatchException.class)
        .isThrownBy(() -> client.overwrite("b", "o", hello, null))
        .satisfies(e -> assertThat(e.retryable()).isTrue());
    var delete = server.requests().getLast();
    assertThat(delete.method()).isEqualTo("DELETE");
    assertThat(delete.uri().getRawPath()).isEqualTo("/storage/v1/b/b/o/o");
    assertThat(query(delete)).containsOnly(entry("ifGenerationMatch", "5"));
  }

  @Test
  void failedDeleteOfMismatchingFileIsReported() {
    server.enqueue(session(), finalized("other".getBytes(UTF_8)), respond(503, "{}"));

    var hello = stream(HELLO);

    assertThatExceptionOfType(ChecksumMismatchException.class)
        .isThrownBy(() -> client.save("b", "o", hello, null))
        .withMessageContaining("deleting the stored file failed")
        .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1))
        .satisfies(e -> assertThat(e.retryable()).isFalse());
  }

  @Test
  void openStreamsVerifiedContent() throws IOException {
    server.enqueue(respond(200, "hello", "x-goog-hash", HELLO_HASH));

    try (var content = client.open("b", "dir/o").orElseThrow()) {
      assertThat(content.readAllBytes()).isEqualTo(HELLO);
    }
    assertThat(request(0).uri().getRawPath()).isEqualTo("/storage/v1/b/b/o/dir%2Fo");
    assertThat(query(request(0))).containsOnly(entry("alt", "media"));
  }

  @Test
  void openRejectsMismatchingContentAtTheEnd() throws IOException {
    server.enqueue(respond(200, "hello", "x-goog-hash", "crc32c=AAAAAA=="));

    try (var content = client.open("b", "o").orElseThrow()) {
      assertThat(content.readNBytes(5)).isEqualTo(HELLO);
      assertThatExceptionOfType(ChecksumMismatchException.class)
          .isThrownBy(content::read)
          .satisfies(e -> assertThat(e.status()).isEqualTo(200));
    }
  }

  @Test
  void openClosedBeforeTheEndIsNotVerified() throws IOException {
    server.enqueue(respond(200, "hello", "x-goog-hash", "crc32c=AAAAAA=="));

    try (var content = client.open("b", "o").orElseThrow()) {
      assertThat(content.read()).isEqualTo('h');
    }
  }

  @Test
  void openOfMissingFileIsEmpty() {
    server.enqueue(respond(404, "{}"));

    assertThat(client.open("b", "o")).isEmpty();
  }

  @Test
  void openFailureCarriesStatus() {
    server.enqueue(respond(503, "busy"));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.open("b", "o"))
        .withMessage("GET /storage/v1/b/b/o/o returned 503: busy")
        .satisfies(e -> assertThat(e.retryable()).isTrue());
  }

  @ParameterizedTest
  @ValueSource(ints = {403, 503})
  void openFailureCarriesTheReason(int status) {
    var reason = "{\"error\":{\"code\":%d,\"message\":\"denied or busy\"}}".formatted(status);
    server.enqueue(respond(status, reason));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.open("b", "o"))
        .withMessage("GET /storage/v1/b/b/o/o returned %d: %s", status, reason)
        .satisfies(e -> assertThat(e.status()).isEqualTo(status));
  }

  @Test
  void openFailureReasonIsCutAt8KiBWithoutSplittingACharacter() {
    // 8 KiB holds 2730 three-byte characters and two bytes of the next, which are dropped.
    server.enqueue(respond(503, "€".repeat(20 * 1024)));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.open("b", "o"))
        .withMessage("GET /storage/v1/b/b/o/o returned 503: " + "€".repeat(2730));
  }

  @Test
  void openFailureReasonIsOnePrintableLine() {
    server.enqueue(
        respond(503, "\r\nbusy\r\n\tERROR forged\u0000\u001b[31m  line\u0085\u2028end\n"));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.open("b", "o"))
        .withMessage("GET /storage/v1/b/b/o/o returned 503: busy ERROR forged [31m line end");
  }

  @Test
  void openFailureReasonShowsFormatCharactersAsSpaces() {
    server.enqueue(respond(503, "\ufeffbusy\u202Egnissim\u200Bfile"));

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.open("b", "o"))
        .withMessage("GET /storage/v1/b/b/o/o returned 503: busy gnissim file");
  }

  @Test
  @Timeout(5)
  void openFailureWithPartlySentBodyReportsWhatArrivedAfterTheTimeout() {
    server.enqueue(stallBody(503, "busy"));

    try (var impatient = client(Duration.ofMillis(500))) {
      assertThatExceptionOfType(GcsClientException.class)
          .isThrownBy(() -> impatient.open("b", "o"))
          .withMessage("GET /storage/v1/b/b/o/o returned 503: busy")
          .satisfies(e -> assertThat(e.status()).isEqualTo(503));
    }
  }

  @Test
  @Timeout(2)
  void openFailureWithStalledBodyReportsTheStatusAfterTheTimeout() {
    server.enqueue(stallBody(503));

    try (var impatient = client(Duration.ofMillis(500))) {
      assertThatExceptionOfType(GcsClientException.class)
          .isThrownBy(() -> impatient.open("b", "o"))
          .withMessage("GET /storage/v1/b/b/o/o returned 503")
          .satisfies(e -> assertThat(e.status()).isEqualTo(503));
    }
  }

  @Test
  @Timeout(3)
  void stalledOpenReadTimesOutAndClosesTheStream() throws IOException {
    server.enqueue(stallBody());

    try (var impatient = client(Duration.ofMillis(500));
        var content = impatient.open("b", "o").orElseThrow()) {
      assertThatExceptionOfType(GcsClientException.class)
          .isThrownBy(content::read)
          .withMessage("GET /storage/v1/b/b/o/o read timed out after PT0.5S")
          .withCauseInstanceOf(TimeoutException.class)
          .satisfies(e -> assertThat(e.retryable()).isTrue());
      assertThatExceptionOfType(GcsClientException.class).isThrownBy(content::read);
    }
  }

  @Test
  void idleLimitAppliesToEachReadNotTheWholeStream() throws IOException {
    var dripped = content(20);
    server.enqueue(
        (request, exchange) -> {
          exchange
              .getResponseHeaders()
              .add("x-goog-hash", "crc32c=" + Checksum.crc32cBase64(dripped));
          exchange.sendResponseHeaders(200, dripped.length);
          for (var b : dripped) {
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
            exchange.getResponseBody().write(b);
            exchange.getResponseBody().flush();
          }
          exchange.close();
        });

    var start = System.nanoTime();
    try (var impatient = client(Duration.ofMillis(500));
        var content = impatient.open("b", "o").orElseThrow()) {
      assertThat(content.readAllBytes()).isEqualTo(dripped);
    }
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(500));
  }

  @Test
  @Timeout(5)
  void closeAbortsUnreadOpenStreamAfterTheRequestTimeout() {
    server.enqueue(stallBody());
    var impatient = client(Duration.ofMillis(500));

    assertThat(impatient.open("b", "o")).isPresent();
    impatient.close();
  }

  @Test
  void openGoesThroughTheDownloadsClientOnly() throws IOException {
    var http = HttpClient.newHttpClient();
    var downloads = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    server.enqueue(respond(200, "hello", "x-goog-hash", HELLO_HASH));
    http.shutdownNow();

    try (var split = client(http, downloads, Duration.ofSeconds(5));
        var content = split.open("b", "o").orElseThrow()) {
      assertThat(content.readAllBytes()).isEqualTo(HELLO);
      assertThatExceptionOfType(GcsClientException.class).isThrownBy(() -> split.load("b", "o"));
    }
    assertThat(server.requests()).hasSize(1);
  }

  @Test
  void closeShutsDownBothClients() {
    var http = HttpClient.newHttpClient();
    var downloads = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    client(http, downloads, Duration.ofSeconds(5)).close();

    assertThat(http.isTerminated()).isTrue();
    assertThat(downloads.isTerminated()).isTrue();
  }

  @Test
  void closedClientRejectsStreamCalls() {
    client.close();
    var content = stream(HELLO);

    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.save("b", "o", content, null))
        .withMessage("Client is closed");
    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.overwrite("b", "o", content, null))
        .withMessage("Client is closed");
    assertThatExceptionOfType(GcsClientException.class)
        .isThrownBy(() -> client.open("b", "o"))
        .withMessage("Client is closed");
    assertThat(server.requests()).isEmpty();
  }
}
