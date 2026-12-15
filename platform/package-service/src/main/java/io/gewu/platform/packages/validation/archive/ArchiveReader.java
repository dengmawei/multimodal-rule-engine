package io.gewu.platform.packages.validation.archive;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.validation.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import org.apache.commons.compress.archivers.zip.*;

/**
 * ZIP32 stored/deflate only. Central directory preflight precedes library allocation. CRC and sizes
 * are checked against actual streamed bytes; filenames never become disk paths.
 */
public final class ArchiveReader {
  public record Snapshot(Path path, PackageDigest digest, long bytes) {}

  public Snapshot snapshot(
      PackageMaterial material, Workspace workspace, ValidationProfile p, ValidationContext c)
      throws IOException {
    c.checkCancelled();
    Path file = workspace.file();
    long total = 0;
    MessageDigest digest = sha256();
    try (InputStream in = material.source().open();
        OutputStream out = Files.newOutputStream(file)) {
      byte[] buffer = new byte[8192];
      int n;
      while (true) {
        c.checkCancelled();
        n = in.read(buffer);
        if (n < 0) break;
        if (n == 0) throw new IOException("source made no progress");
        if (n > p.rawBytes() - total)
          throw ValidationFailure.of("RAW_LIMIT", null, "Original package byte limit exceeded");
        total += n;
        digest.update(buffer, 0, n);
        out.write(buffer, 0, n);
      }
    }
    return new Snapshot(
        file, new PackageDigest("sha256:" + HexFormat.of().formatHex(digest.digest())), total);
  }

  public ArchiveIndex read(Path file, Workspace workspace, Budget budget, ValidationContext c)
      throws IOException {
    var end = preflight(file, budget);
    var result = new LinkedHashMap<String, ArchiveIndex.Entry>();
    var names = new HashMap<String, Boolean>();
    var parents = new HashSet<String>();
    long lastEnd = 0;
    int actualEntries = 0;
    try (var zip =
            ZipFile.builder()
                .setPath(file)
                .setCharset(StandardCharsets.UTF_8)
                .setUseUnicodeExtraFields(false)
                .get();
        var raw = new RandomAccessFile(file.toFile(), "r")) {
      var all = zip.getEntriesInPhysicalOrder();
      while (all.hasMoreElements()) {
        c.checkCancelled();
        ZipArchiveEntry e = all.nextElement();
        actualEntries++;
        if (actualEntries > end.count)
          throw ValidationFailure.of("ZIP_STRUCTURE", null, "Central entry count mismatch");
        String rawName = decode(e.getRawName());
        if (!rawName.equals(e.getName()))
          throw ValidationFailure.of("ZIP_STRUCTURE", null, "Ambiguous ZIP filename encoding");
        String name = ArchivePaths.validate(rawName, e.isDirectory(), budget.profile);
        ArchivePaths.add(names, parents, name, e.isDirectory());
        int mode = e.getUnixMode() & 0170000;
        if ((mode != 0 && mode != (e.isDirectory() ? 0040000 : 0100000)) || e.isUnixSymlink())
          throw ValidationFailure.of(
              "ENTRY_TYPE", name, "Only regular files and directories are admitted");
        if (e.getGeneralPurposeBit().usesEncryption()
            || (e.getRawFlag() & ~(8 | 2048 | 6)) != 0
            || !zip.canReadEntryData(e)
            || (e.getMethod() != 0 && e.getMethod() != 8))
          throw ValidationFailure.of(
              "ZIP_FORMAT", name, "Only unencrypted stored/deflate ZIP entries are admitted");
        for (var extra : e.getExtraFields(true)) {
          int id = extra.getHeaderId().getValue();
          if (!Set.of(0x5455, 0x000a, 0x7875).contains(id))
            throw ValidationFailure.of(
                "ZIP_EXTRA", name, "ZIP extra-field extension is not admitted by this profile");
        }
        if (e.getLocalHeaderOffset() != lastEnd)
          throw ValidationFailure.of(
              "ZIP_STRUCTURE", name, "Preamble, overlap, hidden entry or unaccounted ZIP bytes");
        raw.seek(e.getLocalHeaderOffset());
        byte[] local = new byte[30];
        raw.readFully(local);
        if (u32(local, 0) != 0x04034b50L
            || u16(local, 6) != e.getRawFlag()
            || u16(local, 8) != e.getMethod())
          throw ValidationFailure.of("ZIP_STRUCTURE", name, "Local and central header differ");
        int nl = u16(local, 26), xl = u16(local, 28);
        byte[] localName = new byte[nl];
        raw.readFully(localName);
        if (!Arrays.equals(e.getRawName(), localName)
            || e.getDataOffset() != e.getLocalHeaderOffset() + 30 + nl + xl)
          throw ValidationFailure.of(
              "ZIP_STRUCTURE", name, "Local filename or data offset differs");
        byte[] localExtra = new byte[xl];
        raw.readFully(localExtra);
        checkLocalExtras(localExtra, name);
        if (e.getCompressedSize() < 0
            || e.getDataOffset() > end.offset
            || e.getCompressedSize() > end.offset - e.getDataOffset())
          throw ValidationFailure.of(
              "ZIP_STRUCTURE", name, "Entry extends beyond central directory");
        if (e.getSize() < 0 || e.getSize() > budget.profile.entryBytes())
          throw ValidationFailure.of("ENTRY_LIMIT", name, "Declared entry exceeds byte budget");
        Path target = e.isDirectory() ? null : workspace.file();
        long size = 0;
        var crc = new CRC32();
        var digest = sha256();
        Inflater inflater = e.getMethod() == 8 ? new Inflater(true) : null;
        try (InputStream compressed = zip.getRawInputStream(e);
            InputStream in =
                inflater == null
                    ? compressed
                    : new InflaterInputStream(compressed, inflater, 8192);
            OutputStream out =
                target == null ? OutputStream.nullOutputStream() : Files.newOutputStream(target)) {
          byte[] buffer = new byte[8192];
          int n;
          while (true) {
            c.checkCancelled();
            n = in.read(buffer);
            if (n < 0) break;
            if (n == 0) throw new IOException("archive stream stalled");
            if (n > budget.profile.entryBytes() - size)
              throw ValidationFailure.of("ENTRY_LIMIT", name, "Actual entry exceeds byte budget");
            budget.bytes(n);
            size += n;
            crc.update(buffer, 0, n);
            digest.update(buffer, 0, n);
            out.write(buffer, 0, n);
          }
          if (inflater != null
              && (!inflater.finished() || inflater.getBytesRead() != e.getCompressedSize()))
            throw ValidationFailure.of(
                "ZIP_INTEGRITY",
                name,
                "Compressed stream did not consume its exact declared range");
          if (inflater == null && size != e.getCompressedSize())
            throw ValidationFailure.of(
                "ZIP_INTEGRITY", name, "Stored entry size differs from compressed range");
        } finally {
          if (inflater != null) inflater.end();
        }
        if (size != e.getSize() || crc.getValue() != e.getCrc() || (e.isDirectory() && size != 0))
          throw ValidationFailure.of(
              "ZIP_INTEGRITY", name, "Actual CRC or size differs from central directory");
        lastEnd = e.getDataOffset() + e.getCompressedSize();
        if ((e.getRawFlag() & 8) != 0) {
          raw.seek(lastEnd);
          byte[] dd = new byte[4];
          raw.readFully(dd);
          long first = u32(dd, 0);
          int extra = first == 0x08074b50L ? 12 : 8;
          byte[] tail = new byte[extra];
          raw.readFully(tail);
          long dcrc = extra == 12 ? u32(tail, 0) : first,
              compressed = u32(tail, extra - 8),
              expanded = u32(tail, extra - 4);
          if (dcrc != crc.getValue() || compressed != e.getCompressedSize() || expanded != size)
            throw ValidationFailure.of("ZIP_INTEGRITY", name, "Invalid data descriptor");
          lastEnd += 4 + extra;
        } else if (u32(local, 14) != crc.getValue()
            || u32(local, 18) != e.getCompressedSize()
            || u32(local, 22) != size)
          throw ValidationFailure.of("ZIP_INTEGRITY", name, "Local CRC/size differs");
        result.put(
            name,
            new ArchiveIndex.Entry(
                name,
                e.isDirectory(),
                target,
                size,
                new PackageDigest("sha256:" + HexFormat.of().formatHex(digest.digest()))));
      }
    }
    if (actualEntries != end.count || lastEnd != end.offset)
      throw ValidationFailure.of(
          "ZIP_STRUCTURE", null, "Unaccounted entries or bytes before central directory");
    return new ArchiveIndex(result);
  }

  private record End(int count, long offset) {}

  private End preflight(Path path, Budget budget) throws IOException {
    try (var r = new RandomAccessFile(path.toFile(), "r")) {
      long length = r.length();
      if (length < 22) throw ValidationFailure.of("ZIP_TRUNCATED", null, "ZIP end record missing");
      byte[] tail = new byte[(int) Math.min(length, 65557)];
      r.seek(length - tail.length);
      r.readFully(tail);
      int pos = -1;
      for (int i = tail.length - 22; i >= 0; i--)
        if (u32(tail, i) == 0x06054b50L && i + 22 + u16(tail, i + 20) == tail.length) {
          pos = i;
          break;
        }
      if (pos < 0)
        throw ValidationFailure.of(
            "ZIP_TRUNCATED", null, "Missing end record, truncated archive or trailing bytes");
      int count = u16(tail, pos + 10);
      long size = u32(tail, pos + 12),
          offset = u32(tail, pos + 16),
          end = length - tail.length + pos;
      if (u16(tail, pos + 4) != 0
          || u16(tail, pos + 6) != 0
          || u16(tail, pos + 8) != count
          || count == 65535
          || offset == 0xffffffffL
          || size == 0xffffffffL
          || offset + size != end)
        throw ValidationFailure.of(
            "ZIP_FORMAT",
            null,
            "Multi-disk, ZIP64 or inconsistent central directory is not admitted");
      budget.entries(count);
      // Bound and validate all central records before the archive library indexes them.
      r.seek(offset);
      long consumed = 0;
      for (int i = 0; i < count; i++) {
        byte[] h = new byte[46];
        r.readFully(h);
        if (u32(h, 0) != 0x02014b50L)
          throw ValidationFailure.of("ZIP_STRUCTURE", null, "Invalid central record");
        if (u16(h, 34) != 0)
          throw ValidationFailure.of(
              "ZIP_FORMAT", null, "Entry disk-start must be zero in a single-volume archive");
        int variable = u16(h, 28) + u16(h, 30) + u16(h, 32);
        consumed += 46L + variable;
        if (consumed > size)
          throw ValidationFailure.of(
              "ZIP_STRUCTURE", null, "Central record exceeds declared directory");
        r.seek(r.getFilePointer() + variable);
      }
      if (consumed != size)
        throw ValidationFailure.of("ZIP_STRUCTURE", null, "Central record size mismatch");
      return new End(count, offset);
    }
  }

  private static void checkLocalExtras(byte[] b, String name) {
    int p = 0;
    while (p < b.length) {
      if (p + 4 > b.length) throw ValidationFailure.of("ZIP_EXTRA", name, "Truncated extra field");
      int id = u16(b, p), len = u16(b, p + 2);
      p += 4;
      if (!Set.of(0x5455, 0x000a, 0x7875).contains(id) || len > b.length - p)
        throw ValidationFailure.of("ZIP_EXTRA", name, "Unapproved or malformed local extra field");
      p += len;
    }
  }

  private static String decode(byte[] bytes) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw ValidationFailure.of("ZIP_ENCODING", null, "Entry names must be valid UTF-8");
    }
  }

  private static int u16(byte[] b, int o) {
    return (b[o] & 255) | ((b[o + 1] & 255) << 8);
  }

  private static long u32(byte[] b, int o) {
    return Integer.toUnsignedLong(
        (b[o] & 255) | ((b[o + 1] & 255) << 8) | ((b[o + 2] & 255) << 16) | (b[o + 3] << 24));
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
