package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.materials.PackageInventory;
import io.gewu.platform.packages.validation.archive.*;
import io.gewu.platform.packages.validation.checks.*;
import java.io.*;
import java.util.*;

/**
 * Application use case, no HTTP/install/persistence orchestration. One invocation = one snapshot.
 */
public final class StaticPackageValidator {
  private final ValidationProfile profile;

  public StaticPackageValidator(ValidationProfile profile) {
    this.profile = Objects.requireNonNull(profile);
  }

  public StaticValidationResult validate(PackageMaterial material, ValidationContext context) {
    Objects.requireNonNull(material);
    Objects.requireNonNull(context);
    var checks = new ArrayList<CheckResult>();
    var facts = new ArrayList<StaticValidationResult.ClassFact>();
    Workspace workspace = null;
    PackageDigest digest = null;
    PackageInventory inventory = null;
    boolean released = true;
    try {
      workspace = new Workspace(context.tempParent());
      var reader = new ArchiveReader();
      var snapshot = reader.snapshot(material, workspace, profile, context);
      digest = snapshot.digest();
      if (material.expectedDigest() != null && !digest.equals(material.expectedDigest()))
        throw ValidationFailure.of(
            "DIGEST_MISMATCH", null, "Original byte digest differs from expected digest");
      pass(checks, "integrity");
      var budget = new Budget(profile);
      var index = reader.read(snapshot.path(), workspace, budget, context);
      pass(checks, "archive");
      Manifest manifest;
      try {
        manifest =
            new ManifestJsonCodec()
                .read(JsonDocuments.text(index.requireFile("manifest.json"), profile));
      } catch (WireException ex) {
        throw ValidationFailure.at(
            ex.diagnostic().code(),
            "manifest.json",
            ex.diagnostic().location().jsonPointer(),
            ex.diagnostic().message());
      }
      pass(checks, "manifest");
      var structure = new StructureChecker();
      var jars = structure.check(index, manifest);
      pass(checks, "structure");
      run(checks, "definition.identity", () -> structure.definition(index, manifest, profile));
      run(
          checks,
          "schema",
          () -> {
            var roots = new LinkedHashSet<String>();
            roots.add(manifest.configSchema().value());
            manifest.backend().extensionSchemas().forEach(path -> roots.add(path.value()));
            new SchemaChecker().checkAll(index, roots, profile, context);
          });
      run(
          checks,
          "capabilities",
          () -> checks.addAll(new CapabilityChecker().check(manifest, profile)));
      final Workspace owned = workspace;
      run(
          checks,
          "java.metadata",
          () ->
              facts.addAll(
                  new JavaMetadataChecker().check(index, manifest, jars, owned, budget, context)));
      context.checkCancelled();
      if (checks.stream().noneMatch(check -> check.status() == CheckStatus.FAIL))
        inventory =
            new PackageInventory(
                digest,
                ValidationProfile.ID,
                profile.description(),
                manifest,
                index.entries().values().stream()
                    .filter(entry -> !entry.directory())
                    .map(
                        entry ->
                            new PackageInventory.Entry(
                                new PackagePath(entry.name()), entry.bytes(), entry.digest()))
                    .toList());
    } catch (ValidationFailure e) {
      fail(checks, next(checks), e.diagnostic());
    } catch (IOException e) {
      fail(
          checks,
          next(checks),
          diagnostic(
              "MATERIAL_IO",
              Diagnostic.Severity.ERROR,
              "Source/archive I/O failed or material was truncated"));
    } catch (RuntimeException e) {
      fail(
          checks,
          next(checks),
          diagnostic(
              "VALIDATOR_ERROR",
              Diagnostic.Severity.ERROR,
              "Unexpected validator failure; no static admission conclusion"));
    } finally {
      if (workspace != null)
        try {
          workspace.close();
        } catch (IOException e) {
          released = false;
          fail(
              checks,
              "cleanup",
              diagnostic(
                  "CLEANUP_FAILED",
                  Diagnostic.Severity.ERROR,
                  "Owned temporary material could not be fully removed; host cleanup required"));
        }
      if (released) pass(checks, "cleanup");
    }
    for (String id :
        List.of(
            "integrity",
            "archive",
            "manifest",
            "structure",
            "definition.identity",
            "schema",
            "capabilities",
            "java.metadata"))
      if (checks.stream().noneMatch(c -> c.checkId().equals(id)))
        checks.add(
            new CheckResult(
                id,
                CheckStatus.NOT_VERIFIED,
                List.of(
                    diagnostic(
                        "BLOCKED",
                        Diagnostic.Severity.INFO,
                        "Prerequisite failed or validation was cancelled"))));
    deferred(
        checks,
        "java.spi-closure",
        "Static validation does not resolve host SDK types; exact Planner/Factory type/method"
            + " matching belongs to the separately authorized T04 entry check");
    deferred(
        checks,
        "definition.semantics",
        "Only operatorType identity checked; ports, business fields and resolved requirements"
            + " belong to Planner");
    deferred(
        checks,
        "controlled-load",
        "Class loading, linking, initialization, construction and resource release were not"
            + " executed");
    deferred(
        checks,
        "page-and-runtime",
        "Page resource references/execution/permissions, business behavior and state recovery were"
            + " not verified");
    var diagnostics = checks.stream().flatMap(c -> c.diagnostics().stream()).toList();
    InstallReport report =
        digest == null
            ? null
            : new InstallReport(
                context.reportId(),
                digest,
                ValidationProfile.ID,
                "Java="
                    + Runtime.version()
                    + "; compress=1.28.0; asm=9.11.1; schema=3.0.9; "
                    + profile.description(),
                checks);
    return new StaticValidationResult(
        material.sourceIdentity(),
        report,
        diagnostics,
        facts,
        released,
        released && diagnostics.stream().noneMatch(d -> d.severity() == Diagnostic.Severity.ERROR)
            ? inventory
            : null);
  }

  private static String next(List<CheckResult> checks) {
    for (String id :
        List.of(
            "integrity",
            "archive",
            "manifest",
            "structure",
            "definition.identity",
            "schema",
            "capabilities",
            "java.metadata")) if (checks.stream().noneMatch(c -> c.checkId().equals(id))) return id;
    return "completion";
  }

  @FunctionalInterface
  private interface Check {
    void run() throws IOException;
  }

  private static void run(List<CheckResult> results, String id, Check check) throws IOException {
    try {
      check.run();
      pass(results, id);
    } catch (ValidationFailure e) {
      if (e.diagnostic().code().equals("CANCELLED")) throw e;
      fail(results, id, e.diagnostic());
    }
  }

  private static void pass(List<CheckResult> r, String id) {
    r.add(new CheckResult(id, CheckStatus.PASS, List.of()));
  }

  private static void fail(List<CheckResult> r, String id, Diagnostic d) {
    r.add(new CheckResult(id, CheckStatus.FAIL, List.of(d)));
  }

  private static void deferred(List<CheckResult> r, String id, String message) {
    r.add(
        new CheckResult(
            id,
            CheckStatus.NOT_VERIFIED,
            List.of(diagnostic("DEFERRED", Diagnostic.Severity.INFO, message))));
  }

  private static Diagnostic diagnostic(String code, Diagnostic.Severity severity, String message) {
    return new Diagnostic(
        code,
        severity,
        Diagnostic.Phase.STATIC_INSTALL,
        new Diagnostic.Location(null, null, null),
        message,
        null,
        false,
        null);
  }
}
