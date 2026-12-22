package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * Internal process protocol, never plugin SDK. Caller must authorize exact scope/digest before
 * launch.
 */
public record VerificationRequest(
    Identity attemptId,
    Identity spaceId,
    PackageDigest packageDigest,
    PackageDigest sdkDigest,
    PackageDigest validationProfileDigest,
    String plannerClass,
    String factoryClass,
    List<Jar> jars, List<Extension> extensions, SamplingBinding sampling) {
  public static final String PROFILE_ID = "wp01-entry-1";

  public VerificationRequest(Identity attemptId, Identity spaceId, PackageDigest packageDigest,
      PackageDigest sdkDigest, PackageDigest validationProfileDigest, String plannerClass,
      String factoryClass, List<Jar> jars) {
    this(attemptId, spaceId, packageDigest, sdkDigest, validationProfileDigest, plannerClass,
        factoryClass, jars, List.of());
  }

  public enum ExtensionKind { CODEC, ASYNC_OPERATION }

  public VerificationRequest(Identity attemptId, Identity spaceId, PackageDigest packageDigest,
      PackageDigest sdkDigest, PackageDigest validationProfileDigest, String plannerClass,
      String factoryClass, List<Jar> jars, List<Extension> extensions) {
    this(attemptId, spaceId, packageDigest, sdkDigest, validationProfileDigest, plannerClass,
        factoryClass, jars, extensions, null);
  }

  /** 从本次核验的原包读取，不能由请求方或 Planner 指定版本。 */
  public record SamplingBinding(String packageId, String packageVersion, String operatorType) {
    public SamplingBinding {
      new Identity(packageId);
      new Identity(packageVersion);
      if (operatorType == null || operatorType.isBlank() || operatorType.length() > 1024)
        throw new IllegalArgumentException("SAMPLING_OPERATOR_TYPE");
    }

    public static SamplingBinding from(Manifest manifest) {
      return manifest.requiredCapabilities().contains(ManifestCapabilityRegistry.SAMPLING_GROUP_V1)
          ? new SamplingBinding(manifest.packageId(), manifest.packageVersion(), manifest.operatorType())
          : null;
    }
  }

  public record Extension(ExtensionKind kind, String className) {
    public Extension {
      Objects.requireNonNull(kind);
      VerificationRequest.className(className);
    }
  }

  public static List<Extension> extensions(Manifest.Backend backend) {
    var entries = new ArrayList<Extension>();
    backend.codecs().forEach(c -> entries.add(new Extension(ExtensionKind.CODEC, c.implementationClass())));
    backend.asyncOperations().forEach(op ->
        entries.add(new Extension(ExtensionKind.ASYNC_OPERATION, op.implementationClass())));
    return List.copyOf(entries);
  }

  public VerificationRequest {
    Objects.requireNonNull(attemptId);
    Objects.requireNonNull(spaceId);
    Objects.requireNonNull(packageDigest);
    Objects.requireNonNull(sdkDigest);
    Objects.requireNonNull(validationProfileDigest);
    className(plannerClass);
    className(factoryClass);
    jars = List.copyOf(jars);
    extensions = List.copyOf(extensions);
    if (extensions.size() > 32) throw new IllegalArgumentException("too many package extensions");
    if (jars.isEmpty() || jars.size() > 64)
      throw new IllegalArgumentException("jar count out of bounds");
    var names = new HashSet<String>();
    long total = 0;
    for (Jar jar : jars) {
      if (!names.add(jar.fileName())) throw new IllegalArgumentException("duplicate jar");
      total += jar.size();
    }
    if (total > 256L << 20) throw new IllegalArgumentException("jar size aggregate exceeded");
  }

  static void className(String value) {
    if (value == null
        || value.length() > 512
        || !value.matches("[A-Za-z_$][A-Za-z0-9_$]*([.][A-Za-z_$][A-Za-z0-9_$]*)+"))
      throw new IllegalArgumentException("invalid entry name");
  }

  public record Jar(String fileName, PackageDigest digest, long size) {
    public Jar {
      if (fileName == null || !fileName.matches("[A-Za-z0-9_-]{1,100}[.]jar"))
        throw new IllegalArgumentException("host-owned simple jar name required");
      Objects.requireNonNull(digest);
      if (size < 1 || size > 32L << 20)
        throw new IllegalArgumentException("jar bytes out of bounds");
    }
  }
}
