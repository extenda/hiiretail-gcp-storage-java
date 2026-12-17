package com.retailsvc.gcp.storage;

import java.io.InputStream;
import java.util.Map;
import java.util.Optional;

/**
 * File operations on Google Cloud Storage buckets. Content is checksummed (crc32c) on upload and
 * verified on download.
 */
public interface GcsClient extends AutoCloseable {

  /**
   * Creates a file.
   *
   * @param contentType the content type, or {@code null} for {@code application/octet-stream}
   * @throws AlreadyExistsException if the file exists
   */
  void save(String bucket, String name, byte[] content, String contentType);

  /**
   * Creates or replaces a file.
   *
   * @param contentType the content type, or {@code null} for {@code application/octet-stream}
   */
  void overwrite(String bucket, String name, byte[] content, String contentType);

  /**
   * Creates a file from a stream of any length, sent in chunks through a resumable upload. Holds at
   * most one chunk in memory. Does not close the stream.
   *
   * <p>Once the upload has started, the stream is consumed even when the call fails, so a retry
   * needs a fresh stream: the same one would upload only what is left of it. A failure before it
   * starts (a file that exists when it starts, a closed client, credentials) leaves the stream
   * unread. Reading the stream has no deadline: a source that stalls blocks the call, and neither
   * the request timeout nor {@link #close} can abort it.
   *
   * @param contentType the content type, or {@code null} for {@code application/octet-stream}
   * @throws AlreadyExistsException if the file exists. Usually before any content is read, but a
   *     file created concurrently is reported by the last chunk, after the stream is consumed
   * @throws ChecksumMismatchException if the stored file doesn't match the stream's crc32c. The
   *     stored file is deleted, so no file is left at the name. If that delete fails, the message
   *     says so, the wrong file may remain and needs deleting by hand, and the exception is not
   *     {@link GcsClientException#retryable() retryable}
   */
  void save(String bucket, String name, InputStream content, String contentType);

  /**
   * Creates or replaces a file from a stream of any length, as {@link #save(String, String,
   * InputStream, String)} does.
   *
   * <p>Once the upload has started, the stream is consumed even when the call fails, so a retry
   * needs a fresh stream: the same one would upload only what is left of it. A failure before it
   * starts (a file that exists when it starts, a closed client, credentials) leaves the stream
   * unread. Reading the stream has no deadline: a source that stalls blocks the call, and neither
   * the request timeout nor {@link #close} can abort it.
   *
   * @param contentType the content type, or {@code null} for {@code application/octet-stream}
   * @throws ChecksumMismatchException if the stored file doesn't match the stream's crc32c. If the
   *     server stored it anyway, it is deleted, and the previous version, already replaced, is
   *     gone. If that delete fails, the wrong file may remain, and the exception is not {@link
   *     GcsClientException#retryable() retryable}
   */
  void overwrite(String bucket, String name, InputStream content, String contentType);

  /**
   * {@link #save}s the files in parallel, without stopping at failures.
   *
   * @return the failures by file name, in the files' iteration order; empty when every file was
   *     saved
   * @throws GcsClientException if the client is closed or the calling thread is interrupted
   */
  Map<String, GcsClientException> saveAll(
      String bucket, Map<String, byte[]> files, String contentType);

  /**
   * Reads a file.
   *
   * @return the verified content, or empty if the file doesn't exist
   * @throws ChecksumMismatchException if the content doesn't match its stored crc32c
   */
  Optional<byte[]> load(String bucket, String name);

  /**
   * Opens a file for reading as it arrives. Reading to the end verifies the content against its
   * stored crc32c; a stream closed before the end is not verified.
   *
   * <p>The request timeout covers the response headers, then each read on its own: a read that gets
   * no data within it closes the stream and throws a retryable {@link GcsClientException}. The
   * whole stream has no deadline. Read the stream promptly and close it, before closing the client.
   * Each open stream has its own HTTP/1.1 connection, so a stream read slowly or not at all stalls
   * no other call and no other stream; a stream read to the end returns its connection for reuse,
   * one closed early drops it. Every read checks the idle limit, so wrap the stream in a {@code
   * BufferedInputStream} to read it a byte at a time.
   *
   * @return the content, or empty if the file doesn't exist
   * @throws GcsClientException if the server answers with an error status, within the request
   *     timeout. The message carries the start of the server's reason on one line: at most 8 KiB of
   *     it that arrives in that time, with control, format and separator characters as spaces
   * @throws ChecksumMismatchException from the read that reaches the end, if the content doesn't
   *     match its stored crc32c
   */
  Optional<InputStream> open(String bucket, String name);

  /**
   * Deletes a file.
   *
   * @return {@code false} if the file didn't exist
   */
  boolean delete(String bucket, String name);

  /**
   * Renames a file within a bucket, atomically. Against an emulator, which has no atomic move, it
   * copies and deletes like {@link #moveAcrossBuckets}.
   *
   * @throws AlreadyExistsException if the target exists
   * @throws GcsClientException with status 404 if the source doesn't exist
   */
  void move(String bucket, String from, String to);

  /**
   * Moves a file to another bucket by copying it and then deleting the source. Not atomic: if the
   * delete fails, both files remain.
   *
   * @throws AlreadyExistsException if the target exists
   * @throws GcsClientException with status 404 if the source doesn't exist
   * @throws IllegalArgumentException if both buckets are the same; use {@link #move} instead
   */
  void moveAcrossBuckets(String fromBucket, String from, String toBucket, String to);

  /**
   * Closes the client. Waits up to the request timeout for calls in flight, then aborts them,
   * including streams from {@link #open} that are still open.
   */
  @Override
  void close();
}
