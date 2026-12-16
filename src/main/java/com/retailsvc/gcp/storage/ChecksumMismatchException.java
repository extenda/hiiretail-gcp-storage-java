package com.retailsvc.gcp.storage;

/**
 * Content could not be verified against its crc32c, on download or after a streamed upload.
 * Retrying may succeed.
 */
public class ChecksumMismatchException extends GcsClientException {

  /**
   * @param status the HTTP status of the response that failed verification
   */
  public ChecksumMismatchException(String message, int status) {
    super(message, status, true, null);
  }
}
