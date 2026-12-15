package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.materials.PackageInventory;
import java.util.*;

/**
 * Internal use-case result. A null report means the complete original digest is unavailable. No
 * catalog/install state; deferred checks are never promoted to PASS.
 */
public record StaticValidationResult(
    String sourceIdentity,
    InstallReport report,
    List<Diagnostic> diagnostics,
    List<ClassFact> classFacts,
    boolean resourcesReleased,
    PackageInventory inventory) {
  public StaticValidationResult(
      String sourceIdentity,
      InstallReport report,
      List<Diagnostic> diagnostics,
      List<ClassFact> classFacts,
      boolean resourcesReleased) {
    this(sourceIdentity, report, diagnostics, classFacts, resourcesReleased, null);
  }

  public StaticValidationResult {
    diagnostics = List.copyOf(diagnostics);
    classFacts = List.copyOf(classFacts);
  }

  public boolean staticChecksPassed() {
    return report != null
        && resourcesReleased
        && diagnostics.stream().noneMatch(d -> d.severity() == Diagnostic.Severity.ERROR);
  }

  public record ClassFact(
      String jar,
      String className,
      int major,
      int access,
      String superName,
      List<String> interfaces,
      List<String> publicMethods,
      boolean publicNoArgConstructor) {
    public ClassFact {
      interfaces = List.copyOf(interfaces);
      publicMethods = List.copyOf(publicMethods);
    }
  }
}
