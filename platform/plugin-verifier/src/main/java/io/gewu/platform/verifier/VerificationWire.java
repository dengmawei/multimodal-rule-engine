package io.gewu.platform.verifier;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Identity;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.TreeSet;

/**
 * Bounded versioned local IPC files, separate from untrusted plugin stdout/stderr; no Java
 * serialization.
 */
public final class VerificationWire {
  private VerificationWire() {}

  private static final int MAGIC = 0x47565434, MAX_BYTES = 65536;

  public static void writeRequest(Path target, VerificationRequest r) throws IOException {
    write(
        target,
        out -> {
          out.writeInt(MAGIC);
          out.writeInt(r.sampling() != null ? 4 : r.extensions().isEmpty() ? 2 : 3);
          out.writeInt(1);
          binding(
              out,
              r.attemptId(),
              r.spaceId(),
              r.packageDigest(),
              r.sdkDigest(),
              r.validationProfileDigest());
          out.writeUTF(r.plannerClass());
          out.writeUTF(r.factoryClass());
          out.writeInt(r.jars().size());
          for (var jar : r.jars()) {
            out.writeUTF(jar.fileName());
            out.writeUTF(jar.digest().value());
            out.writeLong(jar.size());
          }
          if (r.sampling() != null || !r.extensions().isEmpty()) {
            out.writeInt(r.extensions().size());
            for (var extension : r.extensions()) {
              out.writeUTF(extension.kind().name());
              out.writeUTF(extension.className());
            }
          }
          if (r.sampling() != null) {
            out.writeUTF(r.sampling().packageId());
            out.writeUTF(r.sampling().packageVersion());
            out.writeUTF(r.sampling().operatorType());
          }
        });
  }

  public static VerificationRequest readRequest(Path path) throws IOException {
    try (var in = open(path)) {
      int revision = in.readInt();
      if (revision < 2 || revision > 4 || in.readInt() != 1) throw new IOException("WIRE_REVISION");
      var b = binding(in);
      String planner = in.readUTF(), factory = in.readUTF();
      int count = count(in, 64);
      var jars = new ArrayList<VerificationRequest.Jar>();
      for (int i = 0; i < count; i++)
        jars.add(
            new VerificationRequest.Jar(
                in.readUTF(), new PackageDigest(in.readUTF()), in.readLong()));
      var extensions = new ArrayList<VerificationRequest.Extension>();
      if (revision >= 3) {
        int extensionCount = count(in, 32);
        if (revision == 3 && extensionCount == 0) throw new IOException("EXTENSION_DECLARATIONS_REQUIRED");
        for (int i = 0; i < extensionCount; i++)
          extensions.add(new VerificationRequest.Extension(
              VerificationRequest.ExtensionKind.valueOf(in.readUTF()), in.readUTF()));
      }
      var sampling = revision == 4
          ? new VerificationRequest.SamplingBinding(in.readUTF(), in.readUTF(), in.readUTF()) : null;
      end(in);
      return new VerificationRequest(
          b.attempt, b.space, b.digest, b.sdk, b.profile, planner, factory, jars, extensions, sampling);
    } catch (IllegalArgumentException e) {
      throw new IOException("INVALID_REQUEST", e);
    }
  }

  public static void writeResult(Path target, VerificationResult r) throws IOException {
    write(
        target,
        out -> {
          out.writeInt(MAGIC);
          out.writeInt(2);
          out.writeInt(2);
          binding(
              out,
              r.attemptId(),
              r.spaceId(),
              r.packageDigest(),
              r.sdkDigest(),
              r.validationProfileDigest());
          out.writeUTF(r.status().name());
          out.writeUTF(r.code());
          out.writeInt(r.constructedEntries());
          out.writeBoolean(r.loaderClosed());
          out.writeInt(r.remainingThreads());
          out.writeUTF(r.javaRuntime());
          out.writeInt(r.unverified().size());
          for (String v : new TreeSet<>(r.unverified())) out.writeUTF(v);
        });
  }

  public static VerificationResult readResult(Path path) throws IOException {
    try (var in = open(path)) {
      if (in.readInt() != 2 || in.readInt() != 2) throw new IOException("WIRE_REVISION");
      var b = binding(in);
      var status = VerificationResult.Status.valueOf(in.readUTF());
      var code = in.readUTF();
      int constructed = in.readInt();
      boolean closed = in.readBoolean();
      int threads = in.readInt();
      String runtime = in.readUTF();
      int count = count(in, 32);
      var unverified = new HashSet<String>();
      for (int i = 0; i < count; i++)
        if (!unverified.add(in.readUTF())) throw new IOException("DUPLICATE_UNVERIFIED");
      end(in);
      return new VerificationResult(
          b.attempt,
          b.space,
          b.digest,
          b.sdk,
          b.profile,
          status,
          code,
          constructed,
          closed,
          threads,
          runtime,
          unverified);
    } catch (IllegalArgumentException e) {
      throw new IOException("INVALID_RESULT", e);
    }
  }

  private record Binding(
      Identity attempt,
      Identity space,
      PackageDigest digest,
      PackageDigest sdk,
      PackageDigest profile) {}

  private static Binding binding(DataInputStream in) throws IOException {
    return new Binding(
        new Identity(in.readUTF()),
        new Identity(in.readUTF()),
        new PackageDigest(in.readUTF()),
        new PackageDigest(in.readUTF()),
        new PackageDigest(in.readUTF()));
  }

  private static void binding(
      DataOutputStream out,
      Identity a,
      Identity s,
      PackageDigest d,
      PackageDigest sdk,
      PackageDigest profile)
      throws IOException {
    out.writeUTF(a.value());
    out.writeUTF(s.value());
    out.writeUTF(d.value());
    out.writeUTF(sdk.value());
    out.writeUTF(profile.value());
  }

  private static int count(DataInputStream in, int max) throws IOException {
    int n = in.readInt();
    if (n < 0 || n > max) throw new IOException("COUNT_LIMIT");
    return n;
  }

  private static void end(DataInputStream in) throws IOException {
    if (in.read() != -1) throw new IOException("TRAILING_BYTES");
  }

  private static DataInputStream open(Path path) throws IOException {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES)
      throw new IOException("WIRE_SIZE_OR_TYPE");
    byte[] bytes;
    try (var in = Files.newInputStream(path)) {
      bytes = in.readNBytes(MAX_BYTES + 1);
    }
    if (bytes.length > MAX_BYTES) throw new IOException("WIRE_SIZE");
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC)
      throw new IOException("WIRE_REVISION");
    return in;
  }

  @FunctionalInterface
  private interface Writer {
    void write(DataOutputStream out) throws IOException;
  }

  private static void write(Path target, Writer writer) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(bytes)) {
      writer.write(out);
    }
    if (bytes.size() > MAX_BYTES) throw new IOException("WIRE_SIZE");
    Path temporary = Files.createTempFile(target.toAbsolutePath().getParent(), ".wire-", ".tmp");
    try {
      try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
        var buffer = java.nio.ByteBuffer.wrap(bytes.toByteArray());
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
      }
      if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
        throw new FileAlreadyExistsException(target.toString());
      Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }
}
