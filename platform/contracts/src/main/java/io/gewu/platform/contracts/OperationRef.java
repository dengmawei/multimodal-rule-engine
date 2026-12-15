package io.gewu.platform.contracts;

import java.util.Map;
import java.util.Objects;

/** 同一逻辑请求所有尝试使用同一声明与三份格式。宿主从受保护的原包重新核对。 */
public record OperationRef(PackageDigest packageDigest, Manifest.AsyncOperation declaration,
    PackageDigest parameterSchemaDigest, PackageDigest resultSchemaDigest,
    PackageDigest continuationSchemaDigest) {
  public OperationRef {
    Objects.requireNonNull(packageDigest);
    Objects.requireNonNull(declaration);
    Objects.requireNonNull(parameterSchemaDigest);
    Objects.requireNonNull(resultSchemaDigest);
    Objects.requireNonNull(continuationSchemaDigest);
  }

  public static OperationRef bind(PackageDigest digest, Manifest.AsyncOperation declaration,
      Map<PackagePath, PackageDigest> schemas) {
    return new OperationRef(digest, declaration, schemas.get(declaration.parameterSchema()),
        schemas.get(declaration.resultSchema()), schemas.get(declaration.continuationSchema()));
  }
}
