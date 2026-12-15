package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.OperatorPlanner;
import java.io.*;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Exact public implementation binding, covering both contracts and SDK, not a major-version guess.
 */
public final class HostFingerprint {
  private HostFingerprint() {}

  public static PackageDigest sdk() throws IOException {
    try {
      return sdk(
          Path.of(Identity.class.getProtectionDomain().getCodeSource().getLocation().toURI()),
          Path.of(
              OperatorPlanner.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
    } catch (java.net.URISyntaxException | IllegalArgumentException e) {
      throw new IOException("SDK_LOCATION", e);
    }
  }

  public static PackageDigest sdk(Path contracts, Path sdk) throws IOException {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var out =
          new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
        for (var item :
            List.of(
                Map.entry(Identity.class.getName(), contracts),
                Map.entry(OperatorPlanner.class.getName(), sdk))) {
          Path location = item.getValue();
          out.writeUTF(item.getKey());
          if (Files.isDirectory(location)) {
            try (var files = Files.walk(location)) {
              for (var file :
                  files
                      .filter(
                          p ->
                              p.toString().endsWith(".class")
                                  && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                      .sorted()
                      .toList()) {
                out.writeUTF(location.relativize(file).toString().replace('\\', '/'));
                out.writeLong(Files.size(file));
                Files.copy(file, out);
              }
            }
          } else {
            out.writeLong(Files.size(location));
            Files.copy(location, out);
          }
        }
      }
      return new PackageDigest("sha256:" + HexFormat.of().formatHex(digest.digest()));
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SDK_FINGERPRINT", e);
    }
  }
}
