package io.gewu.platform.packages.loading;

import io.gewu.platform.contracts.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;

/**
 * Admin-controlled external allowlist, not an upload permission or sandbox. Default is no
 * execution.
 */
public final class TrustedPluginPolicy {
  private record Permit(Identity space, PackageDigest digest) {}

  private final Set<Permit> permits;

  private TrustedPluginPolicy(Set<Permit> permits) {
    this.permits = Set.copyOf(permits);
  }

  public static TrustedPluginPolicy denyAll() {
    return new TrustedPluginPolicy(Set.of());
  }

  /**
   * UTF-8 lines: exact-space-id sha256:hex. Blank lines/comments allowed; no wildcards or partial
   * acceptance. Caller closes stream.
   */
  public static TrustedPluginPolicy read(InputStream source) throws IOException {
    byte[] bytes = source.readNBytes(65537);
    if (bytes.length > 65536) throw new IOException("TRUST_POLICY_LIMIT");
    var permits = new HashSet<Permit>();
    String text =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString();
    try {
      for (String line : text.split("\\R")) {
        String item = line.strip();
        if (item.isEmpty() || item.startsWith("#")) continue;
        String[] parts = item.split("[ \\t]+");
        if (parts.length != 2 || parts[0].contains("*")) throw new IllegalArgumentException();
        if (!permits.add(new Permit(new Identity(parts[0]), new PackageDigest(parts[1]))))
          throw new IllegalArgumentException();
      }
    } catch (IllegalArgumentException e) {
      throw new IOException("INVALID_TRUST_POLICY", e);
    }
    return new TrustedPluginPolicy(permits);
  }

  public boolean permits(Identity space, PackageDigest digest) {
    return permits.contains(
        new Permit(Objects.requireNonNull(space), Objects.requireNonNull(digest)));
  }
}
