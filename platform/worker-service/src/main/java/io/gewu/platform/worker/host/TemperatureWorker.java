package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.HttpTarget;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.*;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** 受信宿主持有一个单规则会话。来源交接和计算各自换代，HTTP 只读取已提交的计算责任。 */
public final class TemperatureWorker implements AutoCloseable {
  private static final Identity STATE = new Identity("temperature-map-v1");
  private static final Duration STOP = Duration.ofSeconds(30);

  public record Grant(ExecutionPlanCodec.Frozen plan, PackageDigest sdk, AssetBindingSnapshot snapshot,
                      ResourceSnapshot destination, HttpTarget.Binding binding,
                      PackageDigest readGrant, String topic, int sourcePartition,
                      Permit intake, KafkaBatchLog.Binding intakeLog, Permit compute, KafkaBatchLog.Binding computeLog) {
    public Grant {
      var input = intake.partition();
      var output = compute.partition();
      if (sourcePartition < 0 || !input.spaceId().equals(output.spaceId())
          || !input.runScope().equals(output.runScope()) || !input.version().equals(output.version())
          || input.stageId().equals(output.stageId()) || !snapshot.ref().groupId().equals(output.partitionId())
          || intakeLog.log().equals(computeLog.log()) || topic.equals(intakeLog.log().topic())
          || topic.equals(computeLog.log().topic()))
        throw new IllegalArgumentException("TEMPERATURE_PARTITION_MISMATCH");
    }

    /** 换代只能更换许可，不能借旧日志换计划、读取授权域、SDK 或真实端点。 */
    PackageDigest scope() {
      return PlanningFingerprint.of("temperature-scope-v1", List.of(plan.digest(), sdk, readGrant,
          binding.endpoint(), binding.capability(), binding.maxAttempts()));
    }
  }

  public record Base(Checkpoint proof, byte[] bytes) {}

  public interface Host {
    /** 复核整个授权，包括旧驱动已停、两份实时许可、物理来源、包持有和目标能力。 */
    void require(Grant grant);
    byte[] archive(Grant grant, ExecutionPlan.NodeSpec node) throws Exception;
    /** 每个分区在事务前持久保管整批，失联时不得清除。 */
    void retain(PartitionBatch batch);
    Optional<PartitionBatch> original(Partition partition);
    /** 仅首次或明确全量重建可返回零号基点，已发布的清单缺失必须拒绝。 */
    Base base(PartitionSnapshot initial);
  }

  private final PassiveOperatorLoader.OwnedPreparation resources;
  private final Grant grant;
  private final Host host;
  private final SharedKafkaReader reader;
  private final IngressRun input;
  private final IngressTarget target;
  private final PartitionScheduler<Map<String, String>> scheduler;
  private final PartitionProjection projection;
  private final HttpDelivery delivery;
  private final Consumer<PartitionBatch> retainInput;

  public static TemperatureWorker open(Grant grant, Host host, Path workspace, Map<String, Object> kafka,
                                       HttpDelivery.Route route, PartitionProjection.Mirror mirror,
                                       long maxLag, Limits limits) throws Exception {
    host.require(grant);
    Objects.requireNonNull(mirror);
    if (maxLag < 1) throw new IllegalArgumentException("STATE_LAG_LIMIT_INVALID");
    if (!grant.sdk().equals(LocalSdkBinding.fingerprint(workspace))
        || !grant.binding().equals(route.target().binding()))
      throw new SecurityException("TEMPERATURE_HOST_MISMATCH");

    var resources = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory(workspace, "temperature-"));
    try {
      return new TemperatureWorker(grant, host, kafka, route, mirror, maxLag, limits, resources);
    } catch (Exception | LinkageError | AssertionError failure) {
      try { resources.close(); }
      catch (Exception release) {
        failure.addSuppressed(release);
        throw new io.gewu.platform.worker.application.PreparationLedger.Unreleased(resources, failure);
      }
      throw failure;
    }
  }

  private TemperatureWorker(Grant grant, Host host, Map<String, Object> kafka, HttpDelivery.Route route,
                            PartitionProjection.Mirror mirror, long maxLag, Limits limits,
                            PassiveOperatorLoader.OwnedPreparation resources) throws Exception {
    this.resources = resources;
    this.grant = grant;
    this.host = host;
    var chain = new TemperatureChain(grant, host, resources);
    var compute = grant.compute().partition();
    var key = new Key(grant.snapshot().stream(), grant.scope(), new Identity("temperature"));
    var devices = new HashMap<Identity, List<Identity>>();
    grant.snapshot().bindings().values().forEach(b -> devices.put(b.deviceId(), List.of(compute.partitionId())));
    var subscription = new Subscription(key, grant.intake().partition(), Map.of(grant.sourcePartition(), 0L),
        compute.stageId(), devices);
    Routing routing = (space, run, version, stage, group) -> group;

    reader = new SharedKafkaReader(kafka, grant.topic(), key, Math.toIntExact(limits.batch().bytes()));
    resources.hold(reader);
    var ingress = KafkaBatchLog.open(kafka, grant.intakeLog(), subscription.start(), IngressRun.VERSION,
        grant.intake(), access(grant.intake(), batch -> {}));
    resources.hold(ingress);
    retainInput = recover(ingress);
    input = new IngressRun(subscription, routing, (plan, owner) -> host.require(grant), grant.intake(), ingress);

    // 先查证两个日志的原尝试，逐项核对已接管输入，再恢复状态和派发能力。
    var start = new Boundary(compute, 0, 0, subscription.start().frameDigest());
    var journal = KafkaBatchLog.open(kafka, grant.computeLog(), start, STATE,
        grant.compute(), access(grant.compute(), input::requireAccepted));
    resources.hold(journal);
    var retainOutput = recover(journal);
    target = new IngressTarget(input, grant.compute(), journal);
    var base = host.base(PartitionSnapshot.initial(journal));
    var io = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
    resources.hold(() -> {
      io.shutdown();
      if (!io.awaitTermination(STOP.toMillis(), TimeUnit.MILLISECONDS)) throw new IllegalStateException("MIRROR_BUSY");
    });
    projection = new PartitionProjection(journal, grant.compute(), base.proof(), base.bytes(), mirror, io, maxLag);
    delivery = new HttpDelivery(journal, grant.compute(), (owner, binding) -> {
      host.require(grant);
      if (!grant.compute().equals(owner) || !grant.binding().equals(binding))
        throw new SecurityException("TEMPERATURE_DELIVERY_DENIED");
    }, List.of(route));
    resources.hold(() -> {
      delivery.close();
      if (!delivery.awaitTermination(STOP)) throw new IllegalStateException("DELIVERY_BUSY");
    });
    scheduler = new PartitionScheduler<>(limits, routing);
    resources.hold(() -> {
      scheduler.close();
      if (!scheduler.awaitTermination(STOP)) throw new IllegalStateException("TEMPERATURE_BUSY");
    });
    scheduler.registerRecovered(projection, chain::restore, new Quota(1, 1, 1), (previous, event) -> {
      host.require(grant);
      return chain.apply(previous, event);
    }, retainOutput);
  }

  private PartitionJournal.Access access(Permit expected, Consumer<PartitionBatch> verify) {
    return new PartitionJournal.Access() {
      public void requireWriter(Permit permit) {
        if (!expected.equals(permit)) throw new SecurityException("TEMPERATURE_OWNER_MISMATCH");
        host.require(grant);
      }
      public void requireAccepted(PartitionBatch batch) { verify.accept(batch); }
    };
  }

  private Consumer<PartitionBatch> recover(PartitionJournal journal) {
    var prior = host.original(journal.start().partition());
    if (prior.isEmpty()) return host::retain;
    var batch = prior.get();
    var outcome = journal.lookup(batch.reference()).outcome();
    if (outcome == Outcome.COMMITTED) return host::retain;
    if (outcome != Outcome.NOT_COMMITTED) throw new IllegalStateException("TEMPERATURE_QUERY_REQUIRED");

    // 仅证明未提交后允许重做，必须仍是原前驱、原采样和相同候选。
    return next -> {
      if (next.predecessor().commitSeq() <= batch.predecessor().commitSeq()
          && (!next.predecessor().equals(batch.predecessor()) || !next.steps().equals(batch.steps())))
        throw new IllegalStateException("TEMPERATURE_RETRY_CONFLICT");
      host.retain(next);
    };
  }

  /** 单线程推进。先清空已交接前缀，提交未知、限流或镜像暂停时不再拉取。 */
  public boolean advance(Duration timeout) {
    host.require(grant);
    var status = scheduler.status(grant.compute());
    if (status.phase() == Phase.UNKNOWN || status.phase() == Phase.FAILED)
      throw new IllegalStateException("TEMPERATURE_RECOVERY_REQUIRED", status.failure());
    if (status.phase() != Phase.IDLE) return false;
    target.reconcile();
    var pending = target.offer(scheduler);
    if (pending.isPresent()) return accepted(pending.get());

    var request = input.request(grant.sourcePartition());
    var row = reader.poll(request, timeout);
    if (row.isEmpty()) return false;
    request.commit(row.get(), retainInput);
    target.offer(scheduler).ifPresent(TemperatureWorker::accepted);
    return true;
  }

  private static boolean accepted(Admission result) {
    if (result != Admission.ACCEPTED && result != Admission.FULL)
      throw new IllegalStateException("TEMPERATURE_ADMISSION_" + result);
    return result == Admission.ACCEPTED;
  }

  public CompletionStage<HttpDelivery.Result> deliver() {
    return deliverBatch(1).thenApply(results -> results.get(0));
  }

  public CompletionStage<List<HttpDelivery.Result>> deliverBatch(int limit) {
    return delivery.pollBatch(grant.binding().target().targetId(), limit).thenApply(results -> {
      // 额度可能在计算线程登记 THROTTLED 之前已释放。下一轮空闲扫描也要复查，避免丢失唤醒。
      if (results.stream().anyMatch(result -> result.status() != null
          && result.status().progress().state() == ResultDelivery.State.ACKNOWLEDGED)
          || (results.get(0).operation() == HttpDelivery.Operation.IDLE && backlog().outstanding() == 0))
        scheduler.resumeDelivery(grant.compute());
      return results;
    });
  }

  public HttpDelivery.Backlog backlog() { return delivery.backlog(grant.binding().target().targetId()); }
  public Boundary head() { return target.reconcile(); }
  public long nextOffset() { return input.next().get(grant.sourcePartition()); }
  public long fetched() { return reader.fetched(); }
  public PartitionSnapshot checkpoint() { return projection.checkpoint(); }
  public PartitionProjection.Status refresh() {
    projection.refresh();
    scheduler.resumeProjection(grant.compute());
    return projection.status();
  }

  /** 停领后由宿主调用。未退出时保留日志与包句柄，允许再次等待释放。 */
  @Override public void close() throws Exception { resources.close(); }
}
