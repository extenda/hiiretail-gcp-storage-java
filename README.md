# Extenda Hii Retail GCP Storage client
Simple file operations (save, load, stream, move, delete) on Google Cloud Storage for JDK 25+, over the GCS JSON API.

[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=extenda_hiiretail-gcp-storage-java&metric=alert_status&token=38cd6e4249d32992ab84592be19958602fb47b4d)](https://sonarcloud.io/dashboard?id=extenda_hiiretail-gcp-storage-java)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=extenda_hiiretail-gcp-storage-java&metric=coverage&token=38cd6e4249d32992ab84592be19958602fb47b4d)](https://sonarcloud.io/dashboard?id=extenda_hiiretail-gcp-storage-java)
[![Code Smells](https://sonarcloud.io/api/project_badges/measure?project=extenda_hiiretail-gcp-storage-java&metric=code_smells&token=38cd6e4249d32992ab84592be19958602fb47b4d)](https://sonarcloud.io/dashboard?id=extenda_hiiretail-gcp-storage-java)

## Configuration

The library talks to the [GCS JSON API](https://cloud.google.com/storage/docs/json_api) with
`java.net.http.HttpClient`. It authenticates with Google application default credentials, scoped to
`devstorage.read_write`. That covers Cloud Run/GKE, service account keys, impersonation,
`gcloud auth application-default login` and workload identity federation.

These settings are read from system properties first, then environment variables. Blank values are
ignored.

* `STORAGE_EMULATOR_HOST`

  URL of an emulator, **including the scheme**, e.g. `http://localhost:9023`. When set, the client
  sends no real credentials.

* `STORAGE_REQUEST_TIMEOUT_SECONDS`

  Deadline for each request, including the response body. Defaults to `60`.
  `GcsClientFactory.withRequestTimeout(Duration)` takes precedence. Each chunk of a streamed
  upload gets its own deadline, one second longer per 128 KiB of chunk size (about 1 Mbit/s;
  188 s for the default 16 MiB chunk). For `open` it covers the response headers and then each
  read on its own, as an idle limit: a read that gets no data in time closes the stream and throws
  a retryable `GcsClientException`. So a large file has no overall deadline. Reading
  the `InputStream` given to `save` or `overwrite` has no deadline either: a source that stalls,
  such as a stalled writer in the pipe example below, blocks the call, and neither the request
  timeout nor `close()` can abort it.

### Docker compose example

```yaml
services:
  cloudstorage:
    image: oittaa/gcp-storage-emulator:v2026.07.19
    command: >
      start
        --default-bucket=test-bucket
        --host 0.0.0.0
        --port 9023
    environment:
      STORAGE_DIR: cloudstorage
    volumes:
      - ./cloudstorage:/cloudstorage
    ports:
      - "9023:9023"
```

## Dependency

```xml
<dependency>
  <groupId>com.retailsvc</groupId>
  <artifactId>hiiretail-gcp-storage-java</artifactId>
  <version>x.y.z</version>
</dependency>
```

## Usage

Create one client and reuse it. It is thread safe.

```java
try (GcsClient client = new GcsClientFactory()
    .withRequestTimeout(Duration.ofSeconds(30)) // optional
    .withMaxConcurrency(8)                      // optional, parallel uploads in saveAll (default 16)
    .withChunkSize(8 * 1024 * 1024)             // optional, streamed upload chunk (default 16 MiB)
    .create()) {

  client.save("my-bucket", "reports/2026/report.pdf", pdf, "application/pdf"); // create only
  client.overwrite("my-bucket", "reports/latest.pdf", pdf, "application/pdf"); // create or replace
  Optional<byte[]> report = client.load("my-bucket", "reports/2026/report.pdf"); // empty if missing

  try (InputStream export = Files.newInputStream(path)) {                     // any length
    client.save("my-bucket", "exports/export.xml", export, "application/xml"); // or overwrite
  }
  Optional<InputStream> opened = client.open("my-bucket", "exports/export.xml"); // empty if missing
  try (InputStream in = opened.orElseThrow()) {
    // read to the end to verify the crc32c
  }

  client.move("my-bucket", "reports/2026/report.pdf", "archive/2026/report.pdf"); // atomic
  client.moveAcrossBuckets("my-bucket", "archive/2026/report.pdf", "cold-bucket", "2026/report.pdf");
  client.delete("cold-bucket", "2026/report.pdf");

  Map<String, GcsClientException> failures = client.saveAll("my-bucket", files, "text/csv");
}
```

* **Integrity:** uploads send a crc32c of the content, and GCS rejects them if it doesn't match.
  `load` verifies the downloaded bytes against the stored crc32c and throws
  `ChecksumMismatchException` if they differ.
* **Streams:** `save` and `overwrite` with an `InputStream` upload through a GCS resumable upload
  session, one chunk at a time, and hold one chunk (`withChunkSize`, a multiple of 256 KiB, default
  16 MiB) in memory. They don't close the stream. The crc32c of the whole stream goes with the last
  chunk; a mismatch throws `ChecksumMismatchException` and deletes the stored file. If that delete
  fails, the message says so, the wrong file may remain and needs deleting by hand, and the
  exception is not `retryable()`. When sending fails, the client cancels the session, best effort;
  an abandoned session expires on its own. Once the upload has started, the stream is consumed
  even when the call fails, so a retry needs a fresh stream: the same one would upload only what is
  left of it. A failure before it starts (a file that exists when it starts, a closed client,
  credentials) leaves the stream unread. `save` usually reports an existing file that way, but a
  file created concurrently is reported by the last chunk, after the stream is consumed. `open`
  returns the content as it arrives; the read that reaches the end verifies the crc32c and throws
  `ChecksumMismatchException` on a mismatch. A stream closed before the end is not verified.
* **Mocks:** the `InputStream` overloads make a bare `null`, Mockito `any()` or `eq(null)` for the
  content ambiguous between `save(..., byte[], ...)` and `save(..., InputStream, ...)` (and the
  same for `overwrite`). Use a typed matcher such as `any(byte[].class)`.
* **Open streams:** each read gets the request timeout as an idle limit, so a read from a stalled
  server fails with a retryable `GcsClientException` and closes the stream; the stream as a whole
  has no deadline. Read the stream promptly and close it. Every read checks the idle limit, so wrap
  the stream in a `BufferedInputStream` to read it a byte at a time. When `open` fails with an
  error status, it throws within the request timeout, and the message carries at most 8 KiB of the
  server's reason that arrives in that time, on one line, with control, format and separator
  characters as spaces. `open` uses an HTTP/1.1 client of its own, so a stream read slowly or not at
  all doesn't stall `load`, `save`, `saveAll` or other open streams. Each open stream holds its own
  TCP/TLS connection, and the JDK sets no per-host limit on them; a stream read to the end returns
  its connection to the pool, one closed early drops it. The second client costs one more selector
  thread per `GcsClient`. `close()` on the client waits up to the request timeout for calls in
  flight on both clients, then aborts them, including streams still open.
* **Existing files:** `save`, `saveAll`, `move` and `moveAcrossBuckets` never replace a file; they
  fail with `AlreadyExistsException`. Use `overwrite` to replace one.
* **Move:** `move` renames a file within a bucket atomically. `moveAcrossBuckets` copies the file to
  another bucket and then deletes the source; if the delete fails, both files remain. Emulators have
  no atomic move, so against one `move` copies and deletes too.
* **Batches:** `saveAll` saves the files in parallel, at most `withMaxConcurrency` (default 16) at a
  time across the client, and returns the failures by name in the files' iteration order.
* **Threads:** the client runs its HTTP I/O on virtual threads, and `saveAll` uploads on virtual
  threads too, so waiting for GCS never occupies a platform thread.
* **Errors:** failures throw `GcsClientException`, whose `status()` is the HTTP status (0 when there
  was no response) and whose `retryable()` says whether retrying may help. The exceptions have
  public constructors, so test doubles can throw them.
* **Limits:** `saveAll`, `move` and `moveAcrossBuckets` take no streams. Files stored with
  `Content-Encoding: gzip` fail checksum verification.

### Retrying after an error

The client never retries on its own. `retryable()` is true for timeouts, I/O errors, 408, 429 and
5xx responses, and for `ChecksumMismatchException`, except when a streamed upload stored a
mismatching file that could not be deleted. Credential failures follow google-auth's own
verdict, so a revoked key is not retryable. Retry only retryable errors, with a backoff:

```java
static void withRetry(Runnable call) throws InterruptedException {
  var delay = Duration.ofMillis(200);
  for (int attempt = 1; ; attempt++) {
    try {
      call.run();
      return;
    } catch (GcsClientException e) {
      if (!e.retryable() || attempt == 5) {
        throw e;
      }
      Thread.sleep(delay);
      delay = delay.multipliedBy(2);
    }
  }
}
```

A retried `save` fails with `AlreadyExistsException` if an earlier attempt succeeded but its
response was lost. If the file can only be your own, treat that as done. A mismatching file that
could not be deleted is not retried, so it never shows up here as saved:

```java
try {
  withRetry(() -> client.save(bucket, name, content, contentType));
} catch (AlreadyExistsException e) {
  // saved by an earlier attempt
}
```

`saveAll` doesn't throw for individual files. Retry the ones that failed with a retryable error:

```java
Map<String, GcsClientException> failures = client.saveAll(bucket, files, contentType);
Map<String, byte[]> retry = failures.entrySet().stream()
    .filter(failure -> failure.getValue().retryable())
    .collect(Collectors.toMap(Map.Entry::getKey, failure -> files.get(failure.getKey())));
if (!retry.isEmpty()) {
  Thread.sleep(Duration.ofMillis(500));
  failures = client.saveAll(bucket, retry, contentType);
}
```

### Streaming a JSON or XML document

Serialisers write to an `OutputStream`, while `save` and `overwrite` read an `InputStream`. To
upload a document while it is serialised, without holding it in memory, connect the two with a pipe:
the serialiser writes to a `PipedOutputStream` on a second thread, and `save` reads the connected
`PipedInputStream` on the calling thread.

```java
interface DocumentWriter {
  /** Writes the whole document; must throw if writing fails (no PrintWriter or PrintStream). */
  void writeTo(OutputStream out) throws Exception;
}

static void saveStreamed(
    GcsClient client, String bucket, String name, String contentType, DocumentWriter writer)
    throws IOException {
  try (var threads = Executors.newVirtualThreadPerTaskExecutor();
      var pipe = new PipedInputStream(64 * 1024)) { // the default buffer is 1 KiB
    var out = new PipedOutputStream(pipe);
    Future<?> written = threads.submit(() -> {
      try (out) { // closing ends the stream, also when the writer fails
        writer.writeTo(out);
      }
      return null;
    });
    var content = new FilterInputStream(pipe) {
      @Override
      public int read() throws IOException {
        int b = super.read();
        return b < 0 ? endOfStream(written) : b;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        return n < 0 ? endOfStream(written) : n;
      }
    };
    try {
      client.save(bucket, name, content, contentType);
    } finally {
      written.cancel(true); // no-op once the writer is done; interrupts it when save fails
    }
  }
}

private static int endOfStream(Future<?> written) throws IOException {
  try {
    written.get();
    return -1;
  } catch (ExecutionException e) {
    throw new IOException("Writing the document failed", e.getCause());
  } catch (InterruptedException e) {
    Thread.currentThread().interrupt();
    throw new InterruptedIOException("Interrupted waiting for the writer");
  }
}
```

A JSON document, written with the JDK only. With Jackson or Gson the body is
`mapper.writeValue(json, orders)` or `gson.toJson(orders, json)`:

```java
static void writeJson(List<Order> orders, Writer json) throws IOException {
  json.write('[');
  var separator = "";
  for (Order order : orders) {
    json.write(separator);
    json.write(order.toJson());
    separator = ",";
  }
  json.write(']');
}

saveStreamed(client, bucket, "exports/orders.json", "application/json", out -> {
  try (var json = new OutputStreamWriter(out, UTF_8)) {
    writeJson(orders, json);
  }
});
```

An XML document, written with `javax.xml.stream`:

```java
saveStreamed(client, bucket, "exports/orders.xml", "application/xml", out -> {
  XMLStreamWriter xml = XMLOutputFactory.newFactory().createXMLStreamWriter(out, "UTF-8");
  xml.writeStartDocument("UTF-8", "1.0");
  xml.writeStartElement("orders");
  for (Order order : orders) {
    xml.writeStartElement("order");
    xml.writeAttribute("id", order.id());
    xml.writeCharacters(order.total().toPlainString());
    xml.writeEndElement();
  }
  xml.writeEndElement();
  xml.writeEndDocument();
  xml.close(); // flushes, but leaves out open; saveStreamed closes it
});
```

* **Close the pipe:** `save` reads until the `PipedOutputStream` is closed, so a writer that never
  closes it hangs the upload. `saveStreamed` closes it in `try (out)` on the writer thread.
* **Writer failures:** a closed pipe looks like a complete document, so a writer that fails would
  otherwise save a truncated file. At the end of the stream `saveStreamed` waits for the writer and
  turns its failure into an `IOException`; `save` then throws a `GcsClientException` whose cause
  wraps the writer's exception, and no file is created. That holds only if the writer throws when
  writing fails: don't write through a `PrintWriter` or `PrintStream`, which swallow output errors,
  or check `checkError()` and throw. Use an `OutputStreamWriter`, as the examples do. `retryable()`
  is true for a writer failure as for any read failure, so check the cause before you retry a
  serialiser bug.
* **Stalled writers:** `save` waits for the pipe without a deadline, so a writer that stalls without
  writing or closing the pipe blocks `save`; the request timeout and `close()` don't abort it.
* **Upload failures:** when `save` throws, `saveStreamed` cancels the writer, which interrupts its
  thread, and closes the `PipedInputStream`, so the writer's next write fails. Closing the executor
  waits for the writer thread, so a writer that is busy elsewhere, such as in a slow query between
  writes, and ignores the interrupt holds up `saveStreamed` until it writes again.
* **Threads:** the writer runs on a virtual thread. The pipe's buffer (`64 * 1024` above) lets it
  run ahead of the upload, and the pipe holds no more than that.
* **Retries:** a pipe can be read only once. A retry calls `saveStreamed` again, which runs the
  serialiser again with a fresh pipe.

The simplest option is to serialise to a temp file and stream the file. It costs disk space and a
second pass over the document, but a retry just reopens the file, and the serialiser runs once.
Prefer it when the serialiser is slow or expensive to run again, when you retry, or when the
document has to be complete before you upload it. Prefer the pipe when the document is large and
local disk is small or absent:

```java
Path file = Files.createTempFile("orders-", ".json");
try {
  try (var json = Files.newBufferedWriter(file)) {
    writeJson(orders, json);
  }
  withRetry(() -> {
    try (InputStream in = Files.newInputStream(file)) {
      client.save(bucket, "exports/orders.json", in, "application/json");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  });
} finally {
  Files.deleteIfExists(file);
}
```

## Local development environment

* JDK 25+
* Docker, for the integration tests in `mvn verify`
* Python / pre-commit

### Building

```bash
$ mvn clean package
```

```bash
$ mvn verify
```

#### Install and run the pre-commit hooks before you submit code:

```bash
$ pre-commit install -t pre-commit -t commit-msg
```

## Contribution

Contributions to the project are welcome, but must adhere to a few guidelines:

 * [Conventional commits](https://www.conventionalcommits.org/en/v1.0.0/) should be followed
 * Install and use a `editorconfig` plugin to use the project supplied settings
