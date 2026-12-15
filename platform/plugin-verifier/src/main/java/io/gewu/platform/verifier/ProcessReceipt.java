package io.gewu.platform.verifier;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Local host process evidence only; it is not an installation attempt or execution grant. */
final class ProcessReceipt {
  private ProcessReceipt() {}

  static Properties read(Path file) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("RECEIPT_UNAVAILABLE");
    byte[] bytes;
    try (var in = Files.newInputStream(file)) {
      bytes = in.readNBytes(8193);
    }
    if (bytes.length > 8192) throw new IOException("RECEIPT_LIMIT");
    var result = new Properties();
    result.load(new ByteArrayInputStream(bytes));
    return result;
  }

  static void write(Path file, Properties value) throws IOException {
    var bytes = new ByteArrayOutputStream();
    value.store(bytes, "T04 host process evidence");
    Path temp = Files.createTempFile(file.getParent(), ".receipt-", ".tmp");
    try {
      try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
        var buffer = ByteBuffer.wrap(bytes.toByteArray());
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
      }
      if (Files.exists(file, LinkOption.NOFOLLOW_LINKS))
        throw new FileAlreadyExistsException(file.toString());
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  static Properties identity(VerificationRequest request, ProcessHandle handle) throws IOException {
    var p = new Properties();
    p.setProperty("attempt", request.attemptId().value());
    p.setProperty("space", request.spaceId().value());
    p.setProperty("digest", request.packageDigest().value());
    p.setProperty("sdk", request.sdkDigest().value());
    p.setProperty("profile", request.validationProfileDigest().value());
    p.setProperty("pid", Long.toString(handle.pid()));
    p.setProperty(
        "start",
        handle
            .info()
            .startInstant()
            .orElseThrow(() -> new IOException("PROCESS_START_UNAVAILABLE"))
            .toString());
    return p;
  }

  static boolean matches(Properties p, VerificationRequest r) {
    return r.attemptId().value().equals(p.getProperty("attempt"))
        && r.spaceId().value().equals(p.getProperty("space"))
        && r.packageDigest().value().equals(p.getProperty("digest"))
        && r.sdkDigest().value().equals(p.getProperty("sdk"))
        && r.validationProfileDigest().value().equals(p.getProperty("profile"));
  }

  static boolean sameProcess(Properties p, ProcessHandle handle) {
    try {
      return handle.pid() == Long.parseLong(p.getProperty("pid"))
          && handle
              .info()
              .startInstant()
              .map(t -> t.equals(Instant.parse(p.getProperty("start"))))
              .orElse(false);
    } catch (RuntimeException e) {
      return false;
    }
  }
}
