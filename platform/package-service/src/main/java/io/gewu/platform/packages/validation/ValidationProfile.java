package io.gewu.platform.packages.validation;

/**
 * Resource admission limits, not throughput or sandbox guarantees. Aggregate budgets include JARs.
 */
public record ValidationProfile(
    long rawBytes,
    long expandedBytes,
    long entryBytes,
    int entries,
    int pathLength,
    int pathDepth,
    int jsonBytes,
    int classBytes,
    int jars,
    int schemaNodes,
    int refDepth) {
  public static final String ID = "wp01-static-1";

  public ValidationProfile {
    if (rawBytes <= 0
        || expandedBytes <= 0
        || entryBytes <= 0
        || entryBytes > expandedBytes
        || entries <= 0
        || pathLength < 1
        || pathLength > 1024
        || pathDepth < 1
        || jsonBytes < 1
        || jsonBytes > 1048576
        || classBytes < 1
        || jars < 1
        || schemaNodes < 1
        || refDepth < 1
        || refDepth > 64) throw new IllegalArgumentException("invalid limits");
  }

  public static ValidationProfile defaults() {
    return new ValidationProfile(
        64L << 20, 256L << 20, 32L << 20, 8192, 240, 16, 1 << 20, 2 << 20, 64, 10000, 32);
  }

  public ValidationProfile withEntryBytes(long bytes) {
    return new ValidationProfile(
        rawBytes,
        expandedBytes,
        bytes,
        entries,
        pathLength,
        pathDepth,
        jsonBytes,
        classBytes,
        jars,
        schemaNodes,
        refDepth);
  }

  public String description() {
    return toString()
        + ";schemaBytes="
        + schemaBytes()
        + ";schemaTokens="
        + schemaTokens()
        + ";capabilityDeclarations="
        + capabilityDeclarations();
  }

  public int capabilityDeclarations() {
    return 256;
  }

  /** Aggregate DOM budget also covers annotation/default/enum data, not only schema locations. */
  public long schemaBytes() {
    return Math.min(expandedBytes, 8L * jsonBytes);
  }

  public long schemaTokens() {
    return 16L * schemaNodes;
  }
}
