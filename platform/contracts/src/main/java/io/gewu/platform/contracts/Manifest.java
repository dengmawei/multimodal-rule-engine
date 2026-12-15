package io.gewu.platform.contracts;

import java.util.*;

/**
 * WP01 candidate manifest. Validation here checks descriptor shape, not archive contents or entry
 * loading.
 */
public record Manifest(
    String packageFormatVersion,
    String packageId,
    String packageVersion,
    String operatorType,
    PackagePath definition,
    PackagePath configSchema,
    Compatibility compatibility,
    Set<String> requiredCapabilities,
    Set<String> providedCapabilities,
    Map<String, CapabilityNegotiator.Fallback> optionalCapabilities,
    Backend backend,
    Frontend frontend,
    String displayName,
    String description,
    List<String> category,
    Map<String, String> annotations) {
  public Manifest {
    if (!"1.1-candidate".equals(packageFormatVersion))
      throw new IllegalArgumentException("unsupported packageFormatVersion");
    Checks.token(packageId, "packageId");
    Checks.token(packageVersion, "packageVersion");
    Checks.text(operatorType, "operatorType");
    if (!operatorType.matches("[a-z][a-z0-9_-]*([.][a-z][a-z0-9_-]*)+"))
      throw new IllegalArgumentException("operatorType requires namespace");
    Checks.required(definition, "definition");
    Checks.required(configSchema, "configSchema");
    Checks.required(compatibility, "compatibility");
    Checks.required(backend, "backend");
    Checks.required(frontend, "frontend");
    requiredCapabilities = Checks.capabilities(requiredCapabilities);
    providedCapabilities = Checks.capabilities(providedCapabilities);
    if (!backend.asyncOperations().isEmpty() && !requiredCapabilities.containsAll(
        Set.of("PACKAGE_ASYNC_EXECUTOR_V1", "STRICT_ASYNC_V1")))
      throw new IllegalArgumentException("async entries require package executor and strict async capabilities");
    if (!backend.codecs().isEmpty() && !requiredCapabilities.contains("CUSTOM_CODEC_V1"))
      throw new IllegalArgumentException("codec entries require custom codec capability");
    optionalCapabilities =
        Map.copyOf(Checks.required(optionalCapabilities, "optionalCapabilities"));
    CapabilityNegotiator.negotiate(requiredCapabilities, optionalCapabilities, Set.of());
    if (displayName != null) Checks.text(displayName, "displayName");
    if (description != null) Checks.text(description, "description");
    category = List.copyOf(Checks.required(category, "category"));
    category.forEach(c -> Checks.text(c, "category"));
    annotations = Map.copyOf(Checks.required(annotations, "annotations"));
    annotations.forEach(
        (k, v) -> {
          if (!k.matches("[a-zA-Z][a-zA-Z0-9.-]*:[a-zA-Z0-9._-]+"))
            throw new IllegalArgumentException("annotation must be namespaced");
          Checks.text(v, "annotation");
        });
  }

  public record Compatibility(
      int backendSdkMajor, int frontendBridgeMajor, int javaRelease, String contractProfile) {
    public Compatibility {
      if (backendSdkMajor != 1
          || frontendBridgeMajor != 1
          || javaRelease != 17
          || !"wp01-candidate-1".equals(contractProfile))
        throw new IllegalArgumentException("unsupported compatibility declaration");
    }
  }

  public record Backend(
      String mode,
      PackagePath entryJar,
      PackagePath dependencyDirectory,
      String plannerClass,
      String factoryClass,
      List<Codec> codecs,
      List<AsyncOperation> asyncOperations) {
    public Backend(String mode, PackagePath entryJar, PackagePath dependencyDirectory,
        String plannerClass, String factoryClass) {
      this(mode, entryJar, dependencyDirectory, plannerClass, factoryClass, List.of(), List.of());
    }

    public Backend {
      if (!"java-plugin".equals(mode))
        throw new IllegalArgumentException("unsupported backend mode");
      Checks.required(entryJar, "entryJar");
      if (!entryJar.value().endsWith(".jar"))
        throw new IllegalArgumentException("entryJar must be JAR");
      className(plannerClass);
      className(factoryClass);
      codecs = codecs == null ? List.of() : List.copyOf(codecs);
      asyncOperations = asyncOperations == null ? List.of() : List.copyOf(asyncOperations);
      if (codecs.size() + asyncOperations.size() > 32
          || codecs.stream().map(Codec::id).distinct().count() != codecs.size()
          || asyncOperations.stream().map(AsyncOperation::id).distinct().count() != asyncOperations.size())
        throw new IllegalArgumentException("duplicate or excessive package extension entries");
    }

    public List<PackagePath> extensionSchemas() {
      var paths = new LinkedHashSet<PackagePath>();
      codecs.forEach(codec -> paths.add(codec.valueSchema()));
      for (var op : asyncOperations)
        paths.addAll(List.of(op.parameterSchema(), op.resultSchema(), op.continuationSchema()));
      return List.copyOf(paths);
    }

    private static void className(String n) {
      if (n == null || !n.matches("[A-Za-z_$][A-Za-z0-9_$]*([.][A-Za-z_$][A-Za-z0-9_$]*)+"))
        throw new IllegalArgumentException("invalid entry class");
    }
  }

  /** 入口只标识本包中的实现与格式。安装和恢复分别核实原包字节及 schema。 */
  public record Codec(String id, String interfaceProfile, String implementationClass,
      String formatVersion, PackagePath valueSchema) {
    public Codec {
      Checks.token(id, "codec id");
      Checks.token(formatVersion, "formatVersion");
      Backend.className(implementationClass);
      Objects.requireNonNull(valueSchema);
      if (!"PUBLIC_VALUE_CODEC_V1".equals(interfaceProfile))
        throw new IllegalArgumentException("unsupported codec profile");
    }
  }

  public record AsyncOperation(String id, String interfaceProfile, String implementationClass,
      String operationRevision, PackagePath parameterSchema, PackagePath resultSchema,
      PackagePath continuationSchema, String effectMode, Set<String> requestedCapabilities) {
    public AsyncOperation {
      Checks.token(id, "operation id");
      Checks.token(operationRevision, "operationRevision");
      Backend.className(implementationClass);
      Objects.requireNonNull(parameterSchema);
      Objects.requireNonNull(resultSchema);
      Objects.requireNonNull(continuationSchema);
      requestedCapabilities = Checks.capabilities(requestedCapabilities);
      if (!"PACKAGE_ASYNC_EXECUTOR_V1".equals(interfaceProfile)
          || !Set.of("READ_ONLY", "PURE").contains(effectMode))
        throw new IllegalArgumentException("unsupported async operation profile or effect mode");
    }
  }

  public record Frontend(
      String mode,
      PackagePath entry,
      String previewContextProfile,
      Set<String> requestedCapabilities) {
    public Frontend {
      if (!"iframe".equals(mode)) throw new IllegalArgumentException("unsupported frontend mode");
      Checks.required(entry, "entry");
      if (previewContextProfile != null && !"PACKAGE_PREVIEW_V1".equals(previewContextProfile))
        throw new IllegalArgumentException("unknown preview profile");
      requestedCapabilities = Checks.capabilities(requestedCapabilities);
    }
  }
}
