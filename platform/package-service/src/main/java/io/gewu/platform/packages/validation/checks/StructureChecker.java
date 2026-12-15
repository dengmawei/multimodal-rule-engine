package io.gewu.platform.packages.validation.checks;

import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.ArchiveIndex;
import java.io.IOException;
import java.util.*;

public final class StructureChecker {
  public List<String> check(ArchiveIndex index, Manifest m) {
    String entry = m.backend().entryJar().value(), page = m.frontend().entry().value();
    if (!entry.startsWith("backend/") || !page.startsWith("frontend/") || !page.endsWith(".html"))
      throw ValidationFailure.of(
          "PACKAGE_LAYOUT",
          null,
          "Backend JAR and frontend HTML must remain in their declared resource roots");
    if (m.backend().dependencyDirectory() != null
        && !m.backend().dependencyDirectory().value().equals("backend/lib"))
      throw ValidationFailure.of(
          "PACKAGE_LAYOUT",
          null,
          "This profile admits only backend/lib for private JAR dependencies");
    index.requireFile(m.definition().value());
    index.requireFile(m.configSchema().value());
    m.backend().extensionSchemas().forEach(path -> index.requireFile(path.value()));
    index.requireFile(entry);
    index.requireFile(page);
    var jars = new ArrayList<String>();
    jars.add(entry);
    for (var e : index.entries().values()) {
      String n = e.name();
      if (e.directory()) continue;
      if (n.startsWith("backend/") && !n.equals(entry)) {
        if (m.backend().dependencyDirectory() == null
            || !n.startsWith("backend/lib/")
            || n.substring("backend/lib/".length()).contains("/")
            || !n.endsWith(".jar"))
          throw ValidationFailure.of(
              "UNDECLARED_BACKEND",
              n,
              "Only declared ordinary JAR dependencies are admitted under backend/lib");
        jars.add(n);
      } else if (n.toLowerCase(Locale.ROOT).endsWith(".jar") && !n.equals(entry))
        throw ValidationFailure.of("UNDECLARED_JAR", n, "JAR outside declared backend range");
    }
    return List.copyOf(jars);
  }

  public void definition(ArchiveIndex index, Manifest manifest, ValidationProfile p)
      throws IOException {
    String path = manifest.definition().value();
    var node = JsonDocuments.read(index.requireFile(path), p);
    if (!node.isObject() || !node.has("operatorType") || !node.get("operatorType").isString())
      throw ValidationFailure.at(
          "DEFINITION_SHAPE",
          path,
          "/operatorType",
          "Single definition object with operatorType required");
    if (!node.get("operatorType").stringValue().equals(manifest.operatorType()))
      throw ValidationFailure.at(
          "OPERATOR_TYPE_MISMATCH",
          path,
          "/operatorType",
          "Definition and manifest operatorType differ");
    // The complete definition is owned by Planner; do not silently assert that it has been
    // resolved.
  }
}
