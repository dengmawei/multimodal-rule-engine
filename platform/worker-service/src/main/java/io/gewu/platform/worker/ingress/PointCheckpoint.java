package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.worker.ingress.PointHandoff.Progress;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import tools.jackson.databind.json.JsonMapper;

/** 单机独占运行目录。文件锁随进程退出释放，临时文件永不作为接管凭证。 */
final class PointCheckpoint implements AutoCloseable {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final FileChannel owner;
  private final Path file;
  private final Path staging;

  PointCheckpoint(Path directory) throws IOException {
    file = directory.resolve("progress.json");
    staging = directory.resolve("progress.tmp");
    owner = FileChannel.open(directory.resolve("owner.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    try {
      if (owner.tryLock() == null) throw new IllegalStateException("RUN_IN_USE");
    } catch (IOException | RuntimeException failure) {
      owner.close();
      throw failure;
    }
  }

  private record Envelope(int format, PackageDigest digest, byte[] body) {}

  Progress open(Progress initial, boolean resume) throws IOException {
    if (!resume) {
      if (!Files.notExists(file)) throw new FileAlreadyExistsException(file.toString());
      save(initial);
      return initial;
    }

    var envelope = JSON.readValue(Files.readAllBytes(file), Envelope.class);
    if (envelope.format() != 1 || !PackageDigest.ofBytes(envelope.body()).equals(envelope.digest()))
      throw new IllegalStateException("CHECKPOINT_CORRUPT");

    var saved = JSON.readValue(envelope.body(), Progress.class);
    if (!saved.run().equals(initial.run()) || !saved.plan().equals(initial.plan())
        || !saved.starts().equals(initial.starts()))
      throw new IllegalStateException("CHECKPOINT_MISMATCH");
    return saved;
  }

  /** 先刷盘，再在同一目录原子替换。写入结果存疑时调用方必须关闭并重新查原文件。 */
  void save(Progress candidate) throws IOException {
    var body = JSON.writeValueAsBytes(candidate);
    var bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(new Envelope(1, PackageDigest.ofBytes(body), body)));
    try (var channel = FileChannel.open(staging, StandardOpenOption.CREATE,
        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
      while (bytes.hasRemaining()) channel.write(bytes);
      channel.force(true);
    }
    Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  @Override public void close() throws IOException { owner.close(); }
}
