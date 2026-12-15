package io.gewu.platform.contracts;

import java.util.*;

final class Fixtures {
  static PackageDigest digest() {
    return new PackageDigest("sha256:" + "a".repeat(64));
  }

  static Manifest manifest() {
    return new Manifest(
        "1.1-candidate",
        "gewu-unit-convert",
        "0.1.0",
        "gewu.transform.unit-convert",
        new PackagePath("definition.json"),
        new PackagePath("schemas/config.schema.json"),
        new Manifest.Compatibility(1, 1, 17, "wp01-candidate-1"),
        Set.of(),
        Set.of(),
        Map.of(),
        new Manifest.Backend(
            "java-plugin",
            new PackagePath("backend/operator.jar"),
            new PackagePath("backend/lib"),
            "example.convert.ConvertPlanner",
            "example.convert.ConvertFactory"),
        new Manifest.Frontend(
            "iframe",
            new PackagePath("frontend/index.html"),
            "PACKAGE_PREVIEW_V1",
            Set.of("config.validate")),
        null,
        null,
        List.of(),
        Map.of());
  }

  static PreviewContext preview() {
    return new PreviewContext(
        new Identity("s"),
        new Identity("p"),
        new Identity("temp-node"),
        digest(),
        new Identity("space"),
        "PACKAGE_PREVIEW",
        new Revision("0"),
        new Revision("1"),
        null,
        false,
        Set.of());
  }
}
