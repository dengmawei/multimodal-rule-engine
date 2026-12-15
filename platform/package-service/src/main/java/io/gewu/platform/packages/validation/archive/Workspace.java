package io.gewu.platform.packages.validation.archive;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Only host-generated names are written. No archive entry is resolved on the host filesystem. */
public final class Workspace implements AutoCloseable {
  private final Path root;

  public Workspace(Path parent) throws IOException {
    if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("private temp parent unavailable");
    root = Files.createTempDirectory(parent.toRealPath(), "t03-");
  }

  public Path file() throws IOException {
    return Files.createTempFile(root, "part-", ".bin");
  }

  public Path childDirectory() throws IOException {
    return Files.createTempDirectory(root,"child-");
  }

  @Override
  public void close() throws IOException {
    IOException failure = null;
    // No FOLLOW_LINKS: even an unexpected link is removed as a link, never traversed.
    try (var files = Files.walk(root)) {
      for (Path p : files.sorted(Comparator.reverseOrder()).toList())
        try {
          Files.deleteIfExists(p);
        } catch (IOException e) {
          if (failure == null) failure = e;
          else failure.addSuppressed(e);
        }
    } catch (NoSuchFileException missing) {
      if (!Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) throw missing;
    } catch (UncheckedIOException traversal) {
      var cause = traversal.getCause();
      if (failure != null && failure != cause) cause.addSuppressed(failure);
      throw cause;
    }
    if (failure != null) throw failure;
  }
}
