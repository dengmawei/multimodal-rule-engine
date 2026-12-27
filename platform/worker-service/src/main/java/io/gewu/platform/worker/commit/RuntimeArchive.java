package io.gewu.platform.worker.commit;

import io.gewu.platform.contracts.PackageDigest;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.WRITE;

/** 受控分区卷上的不可变正文。计算帧、恢复基点、未决尝试和下游接管共同持有，不能按一次发送结果删除。 */
public final class RuntimeArchive {
  private final Path root;
  private final int maxBytes;

  public RuntimeArchive(Path root, int maxBytes) {
    if (!root.isAbsolute() || !Files.isDirectory(root, NOFOLLOW_LINKS)
        || maxBytes < 1 || maxBytes == Integer.MAX_VALUE) throw new IllegalArgumentException("ARCHIVE_REQUIRED");
    this.root = root;
    this.maxBytes = maxBytes;
  }

  public void retain(PackageDigest digest, byte[] value) {
    if (value.length > maxBytes || !digest.equals(PackageDigest.ofBytes(value)))
      throw new IllegalArgumentException("ARCHIVE_CONTENT_INVALID");

    var target = root.resolve(digest.value().substring(7));
    try {
      if (!Files.exists(target, NOFOLLOW_LINKS)) {
        var pending = Files.createTempFile(root, "runtime-", ".part");
        try {
          try (var file = FileChannel.open(pending, WRITE, NOFOLLOW_LINKS)) {
            var data = ByteBuffer.wrap(value);
            while (data.hasRemaining()) file.write(data);
            file.force(true);
          }
          Files.createLink(target, pending);
        } catch (FileAlreadyExistsException concurrent) {
          // 同摘要并发写入仍需校验胜方原文。
        } finally {
          Files.deleteIfExists(pending);
        }
      }
      read(digest);
    } catch (IOException unavailable) {
      throw new UncheckedIOException(unavailable);
    }
  }

  public byte[] read(PackageDigest digest) {
    var file = root.resolve(digest.value().substring(7));
    try (var stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
      var bytes = stream.readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes || !digest.equals(PackageDigest.ofBytes(bytes)))
        throw new IllegalStateException("ARCHIVE_CONTENT_INVALID");
      return bytes;
    } catch (IOException unavailable) {
      throw new UncheckedIOException(unavailable);
    }
  }
}
