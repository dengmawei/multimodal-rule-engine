package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.sdk.OperatorPlanner;
import io.gewu.platform.verifier.HostFingerprint;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.zip.ZipFile;

/** 固定计算本进程实际加载的契约和 SDK 字节。Boot 嵌套制品以原始 JAR 字节参与同一算法。 */
public final class LocalSdkBinding {
  private LocalSdkBinding() {}

  public static PackageDigest fingerprint(Path scratch) throws IOException {
    var contracts = Identity.class.getProtectionDomain().getCodeSource().getLocation();
    var sdk = OperatorPlanner.class.getProtectionDomain().getCodeSource().getLocation();
    if (contracts.getProtocol().equals("file") && sdk.getProtocol().equals("file")) return HostFingerprint.sdk();
    var contractLocation = locate(contracts.toExternalForm());
    var sdkLocation = locate(sdk.toExternalForm());
    if (!contractLocation.archive().equals(sdkLocation.archive())) throw new IOException("WORKER_SDK_ARCHIVE_MISMATCH");
    Path contractJar = Files.createTempFile(scratch,"contract-binding-",".jar");
    try {
      Path sdkJar = Files.createTempFile(scratch,"operator-sdk-binding-",".jar");
      try (var boot = new ZipFile(contractLocation.archive().toFile())) {
        copy(boot,contractLocation.entry(),contractJar);
        copy(boot,sdkLocation.entry(),sdkJar);
        return HostFingerprint.sdk(contractJar,sdkJar);
      } finally {
        Files.deleteIfExists(sdkJar);
      }
    } finally {
      Files.deleteIfExists(contractJar);
    }
  }

  private record Location(Path archive,String entry) {}

  private static Location locate(String location) throws IOException {
    String prefix = "jar:nested:";
    int separator = location.lastIndexOf("/!");
    if (!location.startsWith(prefix) || separator<=prefix.length() || !location.endsWith("!/"))
      throw new IOException("WORKER_SDK_LOCATION_UNSUPPORTED");
    String archive = location.substring(prefix.length(),separator);
    if (!archive.startsWith("/")) archive = "/" + archive;
    String entry = location.substring(separator+2,location.length()-2);
    if (!entry.matches("BOOT-INF/lib/[A-Za-z0-9._-]+\\.jar")) throw new IOException("WORKER_SDK_ENTRY_INVALID");
    try {
      return new Location(Path.of(URI.create("file:"+archive)).toRealPath(),entry);
    } catch (IllegalArgumentException invalid) {
      throw new IOException("WORKER_SDK_LOCATION_INVALID");
    }
  }

  private static void copy(ZipFile source,String name,Path to) throws IOException {
    var entry = source.getEntry(name);
    if (entry==null || entry.isDirectory() || entry.getSize()<=0 || entry.getSize()>16_777_216)
      throw new IOException("WORKER_SDK_ENTRY_INVALID");
    try (var in = source.getInputStream(entry)) {
      byte[] payload = in.readNBytes(16_777_217);
      if (payload.length!=entry.getSize()) throw new IOException("WORKER_SDK_ENTRY_SIZE_MISMATCH");
      Files.write(to,payload,StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS);
    }
  }
}
