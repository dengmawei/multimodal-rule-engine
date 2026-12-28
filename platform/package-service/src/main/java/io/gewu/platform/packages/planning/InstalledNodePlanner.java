package io.gewu.platform.packages.planning;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 内部规划用例。读原材料的权限来自安装目录及独立用途，子进程只见宿主私有快照。 */
public final class InstalledNodePlanner {
  public record Provenance(String readId, PackageDigest digest, long catalogGeneration,
      String catalogOperationId, String validationAttemptId, String inventoryDigest, PackageDigest source) {
    private Provenance(PlanningReadStore.Read read, Admission original) {
      this(read.readId(), new PackageDigest(read.digest()), read.catalogGeneration(),
          read.catalogOperationId(), read.validationAttemptId(), read.inventoryDigest(),
          io.gewu.platform.json.PlanningFingerprint.of("planning-original-v1", Arrays.asList(read.sourceOperationId(),
              original.operationId(), original.objectKey(), original.versionId(), original.etag(), original.byteSize(),
              Long.toString(original.revision()))));
    }
  }

  public record Session(Provenance provenance, PackageNodePlanner.Session planner,
      long readUs, long validationUs, long unpackAndPlanUs) implements AutoCloseable {
    Session(Provenance provenance, PackageNodePlanner.Session planner) {
      this(provenance, planner, 0, 0, 0);
    }

    @Override public void close() throws IOException { planner.close(); }
  }

  private record ReadKey(Scope scope, String id) {}
  private final PlanningReadStore store;
  private final ObjectStore objects;
  private final PackageNodePlanner planner;
  private final MaterialPreparer snapshots;
  private final PlanningReadStore.Owner owner;
  private final Clock clock;
  private final Semaphore slots;
  private final Queue<ReadKey> closedReads = new ConcurrentLinkedQueue<>();
  private String recoveryCursor;

  public InstalledNodePlanner(PlanningReadStore store, ObjectStore objects, PackageNodePlanner planner,
      ValidationProfile profile, PlanningReadStore.Owner owner, Clock clock, int concurrentReads) {
    this.store = Objects.requireNonNull(store);
    this.objects = Objects.requireNonNull(objects);
    this.planner = Objects.requireNonNull(planner);
    this.snapshots = new MaterialPreparer(profile);
    this.owner = Objects.requireNonNull(owner);
    this.clock = Objects.requireNonNull(clock);
    if (concurrentReads < 1 || concurrentReads > 64) throw new IllegalArgumentException("PLANNING_READ_LIMIT");
    slots = new Semaphore(concurrentReads);
  }

  /** actor 与 deadline 由包服务认证边界提供。端口从受保护的包内定义读取。 */
  public Session prepare(Scope scope, AuditActor actor, PlanningReadStore.Binding binding,
      long deadlineMillis, ResolveContext node, String configuration, Defaults defaults,
      ValidationContext context) throws IOException {
    var space = new Identity(scope.spaceId());
    if (deadlineMillis <= clock.millis()) throw new AdmissionException("IDENTITY_EXPIRED", 401);
    planner.requireTrusted(space, binding.digest());
    var sdk = planner.sdkDigest();
    var bounded = new ValidationContext(context.reportId(), context.tempParent(),
        () -> context.cancelled().getAsBoolean() || deadlineMillis <= clock.millis());
    bounded.checkCancelled();

    Provenance provenance;
    PreparedMaterial material = null;
    long readUs;
    if (!slots.tryAcquire()) throw new AdmissionException("PLANNING_READER_BUSY", 429);
    try (var lease = new ReadLease(new ReadKey(scope, UUID.randomUUID().toString()))) {
      var admitted = store.acquire(scope, actor, lease.key.id(), binding, owner, sdk, deadlineMillis);
      provenance = new Provenance(admitted.read(), admitted.source());
      bounded.checkCancelled();
      var source = admitted.source();
      long reading = System.nanoTime();
      var original = objects.open(source.objectKey(), source.versionId());
      lease.streamOpened = true;
      try (var stream = new FilterInputStream(original.stream()) {
        @Override public void close() throws IOException {
          super.close();
          lease.streamClosed = true;
        }
      }) {
        if (original.size() != source.byteSize() || !Objects.equals(source.versionId(), original.versionId())
            || !Objects.equals(source.etag(), original.etag()))
          throw new IOException("PLANNING_MATERIAL_CHANGED");
        var sourceAdapter = new PackageMaterial(provenance.readId(), () -> new FilterInputStream(stream) {
          // 租约只接受这里的外层真实关闭。普通快照读取器不提前结束原材料责任。
          @Override public void close() {}
        }, binding.digest());
        material = snapshots.prepare(sourceAdapter, bounded);
        // 原件计时包含打开对象和生成本次私有快照，独立扣出完整静态检查。
        readUs = (System.nanoTime() - reading - material.validationNanos()) / 1000;
        if (material.byteSize() != source.byteSize()) throw new IOException("PLANNING_MATERIAL_CHANGED");
      }
    } catch (IOException | RuntimeException | Error failure) {
      if (material != null) closeAfterFailure(material, failure);
      throw failure;
    }

    PackageNodePlanner.Session session = null;
    try (var captured = material) {
      long preparing = System.nanoTime();
      session = planner.prepare(space, captured, node, configuration, defaults, bounded, sdk);
      return new Session(provenance, session, readUs, captured.validationNanos() / 1000,
          (System.nanoTime() - preparing) / 1000);
    } catch (IOException | RuntimeException | Error failure) {
      if (session != null) closeAfterFailure(session, failure);
      throw failure;
    }
  }

  private final class ReadLease implements AutoCloseable {
    private final ReadKey key;
    private boolean streamOpened;
    private boolean streamClosed;

    private ReadLease(ReadKey key) { this.key = key; }

    @Override public void close() {
      // 关闭失败时保留用途和额度，不能凭超时或重试一个已关闭包装器推断底层流释放。
      if (streamOpened && !streamClosed) return;
      try {
        store.release(key.scope(), key.id(), owner);
        slots.release();
      } catch (RuntimeException | Error failure) {
        // 原获取或释放结果未知。读取从未开始或已确认关闭，允许稍后归并同一责任。
        closedReads.add(key);
        throw failure;
      }
    }
  }

  /**
   * 包服务可在原私有宿主上有界调用。只有实际关闭证明或同一宿主的原 PID/启动时间
   * 证实结束才收敛。指纹相同的工作目录禁止跨主机克隆。
   */
  public synchronized void recoverClosedReads(int limit) {
    if (limit < 1 || limit > 256) throw new IllegalArgumentException("PLANNING_READ_PAGE_INVALID");
    RuntimeException failure = null;
    // 应答未知的责任按队尾重试，避免单个故障阻塞后来已确认关闭的读取。
    int localCount = Math.min(limit, closedReads.size());
    for (int i = 0; i < localCount; i++) {
      var key = closedReads.remove();
      try {
        store.release(key.scope(), key.id(), owner);
        slots.release();
      } catch (RuntimeException unknown) {
        closedReads.add(key);
        failure = recordFailure(failure, unknown);
      }
    }
    try {
      var reads = store.pending(owner.hostFingerprint(), recoveryCursor, limit);
      recoveryCursor = reads.size() == limit ? reads.get(reads.size() - 1).readId() : null;
      for (var read : reads) {
        if (!read.hostFingerprint().equals(owner.hostFingerprint()) || !terminated(read.owner())) continue;
        try { store.release(read.scope(), read.readId(), read.owner()); }
        catch (RuntimeException unknown) { failure = recordFailure(failure, unknown); }
      }
    } catch (RuntimeException unknown) { failure = recordFailure(failure, unknown); }
    if (failure != null) throw failure;
  }

  private static RuntimeException recordFailure(RuntimeException first, RuntimeException latest) {
    if (first == null) return latest;
    if (first != latest) first.addSuppressed(latest);
    return first;
  }

  private static boolean terminated(PlanningReadStore.Owner origin) {
    try {
      var process = ProcessHandle.of(origin.processId());
      return process.isEmpty() || !process.get().isAlive() || process.get().info().startInstant()
          .map(start -> !start.equals(Instant.parse(origin.processStart()))).orElse(false);
    } catch (SecurityException unknown) {
      return false;
    }
  }

  private static void closeAfterFailure(AutoCloseable resource, Throwable failure) {
    try { resource.close(); }
    catch (Exception cleanup) { failure.addSuppressed(cleanup); }
  }
}
