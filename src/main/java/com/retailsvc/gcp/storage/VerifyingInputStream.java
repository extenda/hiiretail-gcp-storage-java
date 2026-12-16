package com.retailsvc.gcp.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/** Hashes what is read and hands the crc32c to a verifier at the end of the stream. */
final class VerifyingInputStream extends InputStream {

  private final InputStream in;
  private final Consumer<String> verifier;
  private final CRC32C crc32c = new CRC32C();

  VerifyingInputStream(InputStream in, Consumer<String> verifier) {
    this.in = in;
    this.verifier = verifier;
  }

  @Override
  public int read() throws IOException {
    var b = in.read();
    if (b < 0) {
      verifier.accept(Checksum.base64(crc32c));
    } else {
      crc32c.update(b);
    }
    return b;
  }

  @Override
  public int read(byte[] buffer, int offset, int length) throws IOException {
    var n = in.read(buffer, offset, length);
    if (n < 0) {
      verifier.accept(Checksum.base64(crc32c));
    } else {
      crc32c.update(buffer, offset, n);
    }
    return n;
  }

  @Override
  public int available() throws IOException {
    return in.available();
  }

  @Override
  public void close() throws IOException {
    in.close();
  }
}
