package io.gewu.platform.packages.admission.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.*;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.admission.security.TestIdentityRealm.Authentication;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

public final class AdmissionService {
  private final AdmissionStore repository;
  private final ObjectStore objects;
  private final Path tempParent;
  private final Clock clock;
  private final String readerInstance = "reader-" + id();

  public AdmissionService(
      AdmissionStore repository, ObjectStore objects, Path tempParent, Clock clock) {
    this.repository = repository;
    this.objects = objects;
    this.tempParent = tempParent;
    this.clock = clock;
  }

  /** 接纳上传请求并先持久化责任；同一空间、用户和请求键重试必须回到原操作，不重新创建责任。 */
  public UploadAccepted begin(Authentication auth, UploadRequest request) {
    Scope scope =
        auth.require(request.identity().spaceId().value(), Permission.UPLOAD, clock.instant());
    auth.assertActor(request.identity().actorId().value());
    if (!request.identity().action().equals("PACKAGE_UPLOAD"))
      throw new AdmissionException("INVALID_ACTION", 400);
    if (request.expectedSize() != null
        && request.expectedSize() > ValidationProfile.defaults().rawBytes())
      throw new AdmissionException("RAW_LIMIT", 413);
    var row =
        new Admission(
            id(),
            id(),
            scope.tenantId(),
            scope.orgId(),
            scope.spaceId(),
            auth.actorId(),
            "PACKAGE_UPLOAD",
            request.identity().requestId().value(),
            request.expectedDigest() == null ? null : request.expectedDigest().value(),
            request.expectedSize(),
            Admission.AWAITING,
            null,
            null,
            null,
            null,
            null,
            null,
            0,
            null);
    var accepted = repository.begin(row, auth.serviceActor());
    return new UploadAccepted(
        new Identity(scope.spaceId()),
        new Identity(accepted.uploadId()),
        new Identity(accepted.operationId()));
  }

  public OperationSnapshot query(Authentication auth, String space, String operation) {
    Scope scope = auth.require(space, Permission.READ, clock.instant());
    var row = repository.get(scope, operation);
    return snapshot(row);
  }

  /** 原包有界读取并核对摘要。对象存储与数据库不是同一事务，写入结果未知时保留原尝试以供查询和接续。 */
  public OperationSnapshot receive(
      Authentication auth, String space, String operation, InputStream bytes) {
    Scope scope = auth.require(space, Permission.UPLOAD, clock.instant());
    var original = repository.get(scope, operation);
    auth.assertActor(original.actorId());
    if (Admission.FAILED.equals(original.phase())
        || Admission.CLEANED.equals(original.phase())
        || Admission.CLEANING.equals(original.phase()))
      throw new AdmissionException("TERMINAL_OPERATION", 409);
    try (var workspace = new Workspace(tempParent)) {
      ArchiveReader.Snapshot data;
      try {
        data =
            new ArchiveReader()
                .snapshot(
                    new PackageMaterial(operation, () -> bytes, null),
                    workspace,
                    ValidationProfile.defaults(),
                    new ValidationContext(
                        new Identity("receive-" + id()), tempParent, () -> false));
      } catch (ValidationFailure e) {
        repository.failInput(scope, operation, "RAW_LIMIT", audit(auth));
        throw new AdmissionException("RAW_LIMIT", 413);
      } catch (IOException e) {
        repository.failInput(scope, operation, "UPLOAD_INTERRUPTED", audit(auth));
        throw new AdmissionException("UPLOAD_INTERRUPTED", 400);
      }
      auth.require(space, Permission.UPLOAD, clock.instant());
      if ((original.expectedDigest() != null
              && !original.expectedDigest().equals(data.digest().value()))
          || (original.expectedSize() != null && original.expectedSize() != data.bytes())) {
        repository.failInput(scope, operation, "CONTENT_MISMATCH", audit(auth));
        throw new AdmissionException("CONTENT_MISMATCH", 409);
      }
      String attempt = id(), key = scope.spaceId() + "/" + operation + "/" + attempt + ".zip";
      var claimed =
          repository.claim(
              scope, operation, data.digest().value(), data.bytes(), attempt, key, audit(auth));
      if (Admission.READY.equals(claimed.phase()) || !attempt.equals(claimed.attemptId()))
        return snapshot(claimed);
      try {
        var receipt = objects.put(key, data.path(), data.bytes(), data.digest().value());
        return snapshot(
            repository.ready(
                scope, operation, attempt, receipt.versionId(), receipt.etag(), audit(auth)));
      } catch (IOException e) {
        throw new AdmissionException("OBJECT_RESULT_UNKNOWN", 503);
      }
    } catch (IOException e) {
      throw new AdmissionException("TEMPORARY_RESOURCE_FAILURE", 503);
    }
  }

  public OperationSnapshot reconcile(Authentication auth, String space, String operation) {
    Scope scope = auth.require(space, Permission.MANAGE, clock.instant());
    var row = repository.get(scope, operation);
    if (!Admission.STORING.equals(row.phase())) return snapshot(row);
    try (var workspace = new Workspace(tempParent);
        var stored = objects.open(row.objectKey(), row.versionId())) {
      var data = copy(operation, stored.stream(), workspace);
      if (!data.digest().value().equals(row.digest()) || data.bytes() != row.byteSize())
        throw new AdmissionException("MATERIAL_INTEGRITY", 409);
      return snapshot(
          repository.ready(
              scope, operation, row.attemptId(), stored.versionId(), stored.etag(), audit(auth)));
    } catch (ObjectStore.Missing e) {
      return snapshot(row);
    } catch (IOException e) {
      throw new AdmissionException("OBJECT_RESULT_UNKNOWN", 503);
    }
  }

  /**
   * Permission and durable use are acquired when opened, not when this lazy descriptor is built.
   */
  public PackageMaterial material(Authentication auth, String space, String operation) {
    Scope scope = auth.require(space, Permission.READ, clock.instant());
    Admission row = repository.get(scope, operation);
    if (!Admission.READY.equals(row.phase()))
      throw new AdmissionException("MATERIAL_NOT_READY", 409);
    return new PackageMaterial(
        operation, () -> openVerified(auth, scope, operation), new PackageDigest(row.digest()));
  }

  private InputStream openVerified(Authentication auth, Scope scope, String operation)
      throws IOException {
    auth.require(scope.spaceId(), Permission.READ, clock.instant());
    String use = id();
    Workspace workspace = null;
    try {
      repository.acquire(scope, operation, use, readerInstance, "RAW_MATERIAL_READ", audit(auth));
      Admission row = repository.get(scope, operation);
      workspace = new Workspace(tempParent);
      ArchiveReader.Snapshot data;
      try (var stored = objects.open(row.objectKey(), row.versionId())) {
        data = copy(operation, stored.stream(), workspace);
      }
      if (!data.digest().value().equals(row.digest()) || data.bytes() != row.byteSize())
        throw new AdmissionException("MATERIAL_INTEGRITY", 409);
      final Workspace owned = workspace;
      InputStream stream = Files.newInputStream(data.path());
      return new FilterInputStream(stream) {
        boolean streamClosed, released;

        private void permitted() {
          auth.require(scope.spaceId(), Permission.READ, clock.instant());
        }

        public int read() throws IOException {
          permitted();
          return super.read();
        }

        public int read(byte[] b, int off, int len) throws IOException {
          permitted();
          return in.read(b, off, len);
        }

        public void close() throws IOException {
          if (!streamClosed) {
            super.close();
            owned.close();
            streamClosed = true;
          }
          if (!released) {
            repository.release(scope, operation, use, audit(auth));
            released = true;
          }
        }
      };
    } catch (IOException | RuntimeException e) {
      try {
        if (workspace != null) workspace.close();
      } finally {
        repository.release(scope, operation, use, audit(auth));
      }
      throw e;
    }
  }

  public OperationSnapshot cancel(Authentication auth, String space, String operation) {
    Scope s = auth.require(space, Permission.MANAGE, clock.instant());
    return snapshot(repository.failInput(s, operation, "CANCELLED", audit(auth)));
  }

  public record UsePage(List<AdmissionStore.MaterialUse> items, boolean truncated) {}

  public UsePage activeUses(Authentication auth, String space, String operation) {
    Scope s = auth.require(space, Permission.MANAGE, clock.instant());
    var uses = repository.activeUses(s, operation);
    return new UsePage(uses.stream().limit(100).toList(), uses.size() > 100);
  }

  /** 只清理已终结且无有效用途的材料；对象删除结果未知不能提前确认清理完成。 */
  public OperationSnapshot cleanup(Authentication auth, String space, String operation) {
    Scope scope = auth.require(space, Permission.MANAGE, clock.instant());
    var row = repository.cleaning(scope, operation, audit(auth));
    try {
      if (row.objectKey() != null) objects.delete(row.objectKey(), row.versionId());
      return snapshot(repository.cleaned(scope, operation, audit(auth)));
    } catch (IOException e) {
      throw new AdmissionException("CLEANUP_RESULT_UNKNOWN", 503);
    }
  }

  private ArchiveReader.Snapshot copy(String id, InputStream in, Workspace w) throws IOException {
    return new ArchiveReader()
        .snapshot(
            new PackageMaterial(id, () -> in, null),
            w,
            ValidationProfile.defaults(),
            new ValidationContext(new Identity("copy-" + id()), tempParent, () -> false));
  }

  public static OperationSnapshot snapshot(Admission a) {
    OperationStatus status =
        switch (a.phase()) {
          case Admission.READY -> OperationStatus.SUCCEEDED;
          case Admission.FAILED -> OperationStatus.FAILED;
          // 移除成功包会释放曾可靠保存的原材料，不能据清理阶段倒推原上传失败。
          // 接纳结果与材料现在是否可读分别解释；失败上传清理仍保留原错误。
          case Admission.CLEANING, Admission.CLEANED ->
              a.errorCode()==null && a.etag()!=null ? OperationStatus.SUCCEEDED : OperationStatus.FAILED;
          case Admission.STORING -> OperationStatus.RUNNING;
          default -> OperationStatus.ACCEPTED;
        };
    List<Diagnostic> ds =
        a.errorCode() == null
            ? List.of()
            : List.of(
                new Diagnostic(
                    a.errorCode(),
                    Diagnostic.Severity.ERROR,
                    Diagnostic.Phase.CONTRACT,
                    new Diagnostic.Location(null, null, null),
                    "Raw-material admission did not complete",
                    null,
                    false,
                    new Identity(a.operationId())));
    return new OperationSnapshot(
        new Identity(a.spaceId()),
        new Identity(a.operationId()),
        new Identity(a.uploadId()),
        status,
        a.digest() == null ? null : new PackageDigest(a.digest()),
        null,
        null,
        ds);
  }

  private static AuditActor audit(Authentication auth) {
    return new AuditActor(auth.actorId(), auth.serviceActor());
  }

  private static String id() {
    return UUID.randomUUID().toString();
  }
}
