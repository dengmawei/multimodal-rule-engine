package io.gewu.platform.contracts;

import java.util.Map;
import java.util.Objects;

/** 恢复必须同时匹配原包、编码入口、格式版本和值结构。 */
public record CodecRef(PackageDigest packageDigest, Manifest.Codec declaration,
    PackageDigest valueSchemaDigest) {
  public CodecRef {
    Objects.requireNonNull(packageDigest);
    Objects.requireNonNull(declaration);
    Objects.requireNonNull(valueSchemaDigest);
  }

  public static CodecRef bind(PackageDigest digest, Manifest.Codec declaration,
      Map<PackagePath, PackageDigest> schemas) {
    return new CodecRef(digest, declaration, schemas.get(declaration.valueSchema()));
  }
}
