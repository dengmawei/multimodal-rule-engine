package io.gewu.platform.packages.references.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.loading.TrustedPluginPolicy;
import io.gewu.platform.packages.planning.PlanningReadStore.Owner;
import io.gewu.platform.packages.planning.persistence.MyBatisPlanningReadStore;
import io.gewu.platform.packages.references.domain.RunPackageReference;
import io.gewu.platform.packages.references.persistence.RunReferenceMapper;
import io.gewu.platform.packages.validation.ValidationProfile;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 原对象先在受保护的读取中核验，网络输出只访问包服务已拥有的快照。 */
public final class RunMaterialReader {
  @FunctionalInterface
  public interface Send {
    void write(RunPackageReference reference, PackageDigest sdkDigest, long length, InputStream bytes) throws IOException;
  }

  private record ReadId(Scope scope, String id) {}
  private final MyBatisPlanningReadStore reads;
  private final RunReferenceMapper references;
  private final ObjectStore objects;
  private final Owner owner;
  private final TrustedPluginPolicy trust;
  private final PackageDigest sdkDigest;
  private final Path workspace;
  private final Clock clock;
  private final Semaphore capacity;
  private final Queue<ReadId> closedReads = new ConcurrentLinkedQueue<>();
  private String cursor;

  public RunMaterialReader(MyBatisPlanningReadStore reads, RunReferenceMapper references, ObjectStore objects,
      Owner owner, TrustedPluginPolicy trust, PackageDigest sdkDigest, Path workspace, Clock clock, int capacity) throws IOException {
    if (!Files.isDirectory(workspace,LinkOption.NOFOLLOW_LINKS)) throw new IOException("RUN_MATERIAL_WORKSPACE_REQUIRED");
    if (capacity<1 || capacity>8) throw new IllegalArgumentException("RUN_MATERIAL_CAPACITY_INVALID");
    this.reads = reads;
    this.references = references;
    this.objects = objects;
    this.owner = owner;
    this.trust = trust;
    this.sdkDigest = sdkDigest;
    this.workspace = workspace.toRealPath();
    this.clock = clock;
    this.capacity = new Semaphore(capacity);
  }

  public void send(Scope scope, String worker, String referenceId, long deadline, Send consumer) throws IOException {
    requireValid(deadline);
    var reference = references.find(scope,new Identity(referenceId).value());
    if (reference==null) throw new AdmissionException("RUN_REFERENCE_NOT_FOUND",404);
    if (!trust.permits(new Identity(scope.spaceId()),new PackageDigest(reference.digest())))
      throw new AdmissionException("RUN_PACKAGE_EXECUTION_NOT_TRUSTED",403);
    if (!capacity.tryAcquire()) throw new AdmissionException("RUN_MATERIAL_READER_BUSY",429);
    var lease = new ReadId(scope,UUID.randomUUID().toString());
    var objectClosed = new AtomicBoolean(true);
    boolean releaseWithSlot = true;
    Path temporary = null;
    try {
      temporary = Files.createTempFile(workspace,"run-package-",".zip");
      MyBatisPlanningReadStore.RunRead material;
      try {
        material = reads.acquireForRun(scope,new AuditActor(worker,worker),lease.id(),referenceId,owner,sdkDigest,deadline,references);
        capture(material.admitted().source(),temporary,deadline,objectClosed);
      } finally {
        // 只归并未打开或已证明真的关闭的对象流。读取关闭失败时由原进程结束证据接续。
        if (!objectClosed.get()) releaseWithSlot = false;
        else {
          try { reads.release(scope,lease.id(),owner); }
          catch (RuntimeException unknown) {
            closedReads.add(lease);
            releaseWithSlot = false;
            throw unknown;
          }
        }
      }
      requireValid(deadline);
      try (var bytes = Files.newInputStream(temporary,LinkOption.NOFOLLOW_LINKS)) {
        consumer.write(material.reference(),sdkDigest,material.admitted().source().byteSize(),bytes);
      }
    } finally {
      try { if (temporary!=null) Files.deleteIfExists(temporary); }
      finally { if (releaseWithSlot) capacity.release(); }
    }
  }

  private void capture(Admission source, Path snapshot, long deadline, AtomicBoolean closed) throws IOException {
    if (source.byteSize()>ValidationProfile.defaults().rawBytes()) throw new IOException("RUN_MATERIAL_LIMIT");
    var raw = objects.open(source.objectKey(),source.versionId());
    closed.set(false);
    try {
      if (source.byteSize()!=raw.size() || !Objects.equals(source.versionId(),raw.versionId())
          || !Objects.equals(source.etag(),raw.etag())) throw new IOException("RUN_MATERIAL_CHANGED");
      var hash = sha256();
      int count;
      long written = 0;
      byte[] buffer = new byte[65536];
      try (var output = Files.newOutputStream(snapshot,StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS)) {
        while ((count=raw.stream().read(buffer)) != -1) {
          requireValid(deadline);
          if (count==0) throw new IOException("RUN_MATERIAL_NO_PROGRESS");
          written += count;
          if (written>source.byteSize()) throw new IOException("RUN_MATERIAL_CHANGED");
          hash.update(buffer,0,count);
          output.write(buffer,0,count);
        }
      }
      if (written!=source.byteSize() || !source.digest().equals("sha256:"+HexFormat.of().formatHex(hash.digest())))
        throw new IOException("RUN_MATERIAL_CHANGED");
    } finally {
      raw.close();
      closed.set(true);
    }
  }

  public synchronized void recoverClosed() {
    int localCount = Math.min(32,closedReads.size());
    for (int i=0;i<localCount;i++) {
      var key = closedReads.remove();
      try {
        reads.release(key.scope(),key.id(),owner);
        capacity.release();
      } catch (RuntimeException unknown) {
        closedReads.add(key);
      }
    }
    var pending = reads.pending(owner.hostFingerprint(),cursor,32);
    cursor = pending.size()==32 ? pending.get(31).readId() : null;
    for (var row : pending)
      if (ended(row.owner())) reads.release(row.scope(),row.readId(),row.owner());
  }

  private static boolean ended(Owner predecessor) {
    try {
      var prior = ProcessHandle.of(predecessor.processId());
      return prior.isEmpty() || !prior.get().isAlive() || prior.get().info().startInstant()
          .map(start -> !start.equals(Instant.parse(predecessor.processStart()))).orElse(false);
    } catch (SecurityException unknown) {
      return false;
    }
  }

  private void requireValid(long deadline) {
    if (clock.millis()>=deadline) throw new AdmissionException("IDENTITY_EXPIRED",401);
  }

  private static MessageDigest sha256() {
    try { return MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }
}
