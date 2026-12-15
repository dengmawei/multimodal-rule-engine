package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.control.ingress.KafkaIngressConsumer;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.TimeDataBatch;
import io.gewu.platform.plan.SamplePlanAdmission;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 把 Kafka 来源绑定到已授权的冻结运行。读取、计算和外部交付分别保留各自的确认。 */
public final class KafkaSourceRun implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(KafkaSourceRun.class);
  private static final int DELIVERY_STEPS_PER_TICK = 16;
  private static final long TICK_DELAY_MILLIS = 100;
  private static final Set<String> WAITING = Set.of("TIME_EXECUTION_PROGRESS_DEPENDENCY_PENDING",
      "TIME_EXECUTION_CAPTURE_PREDECESSOR_PENDING", "TIME_INPUT_SETTLEMENT_REQUIRED",
      "TIME_EXECUTION_CAPTURE_PENDING", "TIME_EXECUTION_FINALIZATION_PENDING", "TIME_DELIVERY_TARGET_CONFIRMATION_PENDING");
  private final Binding binding;
  private final Properties brokerProperties;
  private final String bearer;
  private final RunPreparationAuthority authority;
  private final RunStartStore store;
  private final RunStartCoordinator runtime;
  private final TimeDeliveryCoordinator delivery;
  private final KafkaSourceIntake intake;
  private final ScheduledExecutorService ingressExecutor;
  private final ScheduledExecutorService executionExecutor;
  private final ScheduledExecutorService deliveryExecutor;
  private Context active;
  private Admin admin;
  private boolean framePrunePending;
  private volatile KafkaIngressConsumer source;
  private volatile String registeredOperationId;
  private String reconciledOperationId;
  private String previousFailure;
  private String previousExecutionFailure;
  private String previousDeliveryFailure;

  public record Binding(String spaceId, String requestId, String runSpecFingerprint, String topic,
      Map<Integer, Long> initialOffsets, InputProgress.AnalysisRange range, InputProgress.ContinuousPolicy retention,
      int maxSourceKeys, boolean autoCompactInput, boolean autoReleaseDeliveredResults, boolean finishOnEnd,
      int frameBudget, int dataBatchSize) {
    public Binding {
      new Identity(spaceId);
      new Identity(requestId);
      new PackageDigest(runSpecFingerprint);
      new KafkaIngress.Partition("binding", "topic-id", topic, 0);
      KafkaIngress.requireKeyLimit(retention, maxSourceKeys);
      if (autoCompactInput && retention == null) {
        throw new IllegalArgumentException("KAFKA_AUTO_COMPACT_REQUIRES_CONTINUOUS_INPUT");
      }
      if (autoReleaseDeliveredResults && retention == null) {
        throw new IllegalArgumentException("KAFKA_AUTO_RELEASE_REQUIRES_CONTINUOUS_INPUT");
      }
      initialOffsets = Map.copyOf(initialOffsets);
      if (initialOffsets.isEmpty() || initialOffsets.size() > InputProgress.MAX_PARTITIONS
          || initialOffsets.entrySet().stream().anyMatch(entry -> entry.getKey() < 0 || entry.getValue() < 0)
          || frameBudget < 1 || frameBudget > 128 || dataBatchSize < 1 || dataBatchSize > TimeDataBatch.MAX_ROUNDS) {
        throw new IllegalArgumentException("KAFKA_SOURCE_SETTINGS_INVALID");
      }
    }
  }

  public KafkaSourceRun(Binding binding, Properties brokerProperties, String bearer, RunPreparationAuthority authority,
      RunStartStore store, RunStartCoordinator runtime, TimeDeliveryCoordinator delivery) {
    this.binding = binding;
    this.brokerProperties = brokerProperties;
    this.bearer = bearer;
    this.authority = authority;
    this.store = store;
    this.runtime = runtime;
    this.delivery = delivery;
    this.intake = new KafkaSourceIntake(binding.autoCompactInput(), System::nanoTime);
    this.ingressExecutor = scheduler("kafka-input-run");
    this.executionExecutor = scheduler("kafka-time-execution");
    this.deliveryExecutor = scheduler("kafka-target-delivery");
    ingressExecutor.scheduleWithFixedDelay(this::ingest, 0, TICK_DELAY_MILLIS, TimeUnit.MILLISECONDS);
    executionExecutor.scheduleWithFixedDelay(this::execute, 0, TICK_DELAY_MILLIS, TimeUnit.MILLISECONDS);
    deliveryExecutor.scheduleWithFixedDelay(this::deliver, 0, TICK_DELAY_MILLIS, TimeUnit.MILLISECONDS);
  }

  private static ScheduledExecutorService scheduler(String name) {
    return Executors.newSingleThreadScheduledExecutor(task -> {
      var thread = new Thread(task, name);
      thread.setDaemon(true);
      return thread;
    });
  }

  private void ingest() {
    try {
      var context = resolveContext();
      var actor = context.actor();
      var run = context.run();
      var phase = run.phase();
      if (phase == Phase.COMPLETED || phase == Phase.STOPPED || phase == Phase.FINISHED_HELD) {
        reconcileTerminalSource(context);
        return;
      }
      if (phase == Phase.PREPARED && intake.waiting()) return;
      var gate = phase == Phase.PREPARED ? store.readKafkaRunGate(actor, run) : null;
      if (gate == null || !Gate.PREPARING.equals(gate.mode()) && !Gate.RUNNING.equals(gate.mode())) {
        releaseSource();
        return;
      }

      // 预备阶段可以登记来源。实际拉取与位点确认只在运行门开放后推进。
      active = context;
      if (source == null) open(run, actor);
      if (Gate.RUNNING.equals(gate.mode())) {
        if (framePrunePending) pruneFrames(actor, run);
        if (intake.poll(() -> source.poll(Duration.ofMillis(150)),
            () -> store.compactKafkaInputUnderPressure(actor, run))) framePrunePending = true;
      }
      previousFailure = null;
    } catch (RunStartException rejected) {
      diagnostic(rejected.code());
    } catch (RuntimeException unavailable) {
      // SLA 由原诊断记录解释。日志不打印 broker 私有属性、凭据及消息载荷。
      diagnostic("KAFKA_SOURCE_PROGRESS_UNKNOWN");
      releaseSource();
    }
  }

  private void pruneFrames(Actor actor, Row run) {
    try {
      framePrunePending = store.pruneKafkaReplayFrames(actor, run) > 0;
    } catch (RunStartException rejected) {
      // 未知交付保持保护，后续轮次继续检查。仍可轮询和接管额度内的新输入。
      if (!"TIME_RETENTION_DELIVERY_PENDING".equals(rejected.code())
          && !"TIME_DELIVERY_TARGET_CONFIRMATION_PENDING".equals(rejected.code())) throw rejected;
    }
  }

  private void reconcileTerminalSource(Context context) {
    var run = context.run();
    if (run.operationId().equals(reconciledOperationId) || !registered(context)) {
      releaseSource();
      return;
    }

    // 完成与位点回执可独立收敛。核对已接管前缀后关闭消费者，终态永远不拉取入箱新位置。
    active = context;
    if (source == null) open(run, context.actor());
    if (source.reconcileAcceptedPrefix(Duration.ofMillis(150))) {
      reconciledOperationId = run.operationId();
      previousFailure = null;
      releaseSource();
    }
  }

  private void execute() {
    String failure = null;
    try {
      var context = resolveContext();
      var actor = context.actor();
      var run = context.run();
      var phase = run.phase();
      if (phase != Phase.PREPARED && phase != Phase.STOPPING && phase != Phase.FINISHED_HELD) return;
      var gate = store.readKafkaRunGate(actor, run);
      if (gate == null || !registered(context)) return;

      if (phase == Phase.PREPARED && Gate.RUNNING.equals(gate.mode())) {
        // 只从持久入箱签出工作。Worker 超时或 Kafka 不可达都不改变已接管位置的责任。
        settle(actor, run);
      } else if (binding.finishOnEnd() && Gate.CLOSED.equals(gate.mode())
          && (phase == Phase.STOPPING || phase == Phase.FINISHED_HELD) && store.readTimeInput(actor, run).ended()) {
        finish(actor, run);
      }
    } catch (RunStartException rejected) {
      failure = rejected.code();
    } catch (RuntimeException unavailable) {
      failure = "KAFKA_TIME_EXECUTION_PROGRESS_UNKNOWN";
    }
    if (failure != null && !failure.equals(previousExecutionFailure)) LOG.warn("Kafka 计算待推进，原因 {}", failure);
    previousExecutionFailure = failure;
  }

  private boolean registered(Context context) {
    var operation = context.run().operationId();
    if (operation.equals(registeredOperationId)) return true;

    // 进程重启后即使联系不到 Kafka，持久检查点仍能证明本运行已接管原来源的工作。
    var cursors = store.readKafkaIngress(context.actor(), context.run());
    if (cursors.isEmpty()) return false;
    if (cursors.size() != binding.initialOffsets().size() || cursors.stream().anyMatch(cursor ->
        !binding.topic().equals(cursor.partition().topic())
            || !Long.valueOf(cursor.startOffset()).equals(binding.initialOffsets().get(cursor.partition().number())))) {
      throw new RunStartException("KAFKA_SOURCE_BINDING_CHANGED", 409);
    }
    registeredOperationId = operation;
    return true;
  }

  private Context resolveContext() {
    var actor = authority.authorize(bearer, binding.spaceId());
    var run = store.find(actor, binding.requestId());
    if (!binding.runSpecFingerprint().equals(run.runSpecFingerprint())) {
      throw new RunStartException("KAFKA_SOURCE_RUN_SPEC_MISMATCH", 409);
    }
    return new Context(actor, run);
  }

  private void deliver() {
    var operation = registeredOperationId;
    if (operation == null) return;

    String failure = null;
    try {
      var context = resolveContext();
      if (operation.equals(context.run().operationId())) {
        // 交付独立等待目标响应。每步只取持久队首，恢复仍依据原效果的租约与确认状态。
        delivery.drainKafka(context.actor(), context.run(), DELIVERY_STEPS_PER_TICK);
      }
    } catch (RunStartException rejected) {
      failure = rejected.code();
    } catch (RuntimeException unavailable) {
      failure = "KAFKA_TARGET_DELIVERY_PROGRESS_UNKNOWN";
    }
    if (failure != null && !failure.equals(previousDeliveryFailure)) LOG.warn("Kafka 目标交付待推进，原因 {}", failure);
    previousDeliveryFailure = failure;
  }

  private void open(Row run, Actor actor) {
    if (admin == null) admin = Admin.create(brokerProperties);
    var nativePartitions = KafkaIngressConsumer.describe(admin, binding.topic());
    if (!nativePartitions.stream().map(KafkaIngress.Partition::number).collect(java.util.stream.Collectors.toSet())
        .equals(binding.initialOffsets().keySet())) {
      throw new RunStartException("KAFKA_SOURCE_PARTITION_SETTINGS_MISMATCH", 409);
    }
    var starts = nativePartitions.stream().map(partition ->
        new KafkaIngress.Start(partition, binding.initialOffsets().get(partition.number()))).toList();
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var range = binding.range();
    if (range == null && SamplePlanAdmission.usesBoundedStageTime(plan)) {
      var frozenRange = BoundedStagePlan.range(plan);
      range = new InputProgress.AnalysisRange(frozenRange.startMillis(), frozenRange.endMillis());
    }
    store.registerKafkaIngress(actor, run,
        new KafkaIngress.Registration(new Revision("1"), starts, range, binding.retention(), binding.maxSourceKeys()));
    registeredOperationId = run.operationId();
    // 仅安排清理时机。重新建立来源时从持久基点查回旧进程可能留下的物理清理责任。
    framePrunePending = binding.autoCompactInput();

    var properties = new Properties();
    properties.putAll(brokerProperties);
    properties.put("group.id", "gewu-source-" + run.runId());
    properties.put("enable.auto.commit", "false");
    properties.put("auto.offset.reset", "none");
    properties.put("isolation.level", "read_committed");
    properties.put("allow.auto.create.topics", "false");
    properties.put("max.poll.records", KafkaIngress.MAX_POLL_RECORDS);
    properties.put("key.deserializer", ByteArrayDeserializer.class);
    properties.put("value.deserializer", ByteArrayDeserializer.class);
    var consumer = new KafkaConsumer<byte[], byte[]>(properties);
    try {
      source = new KafkaIngressConsumer(consumer, admin, binding.topic(),
          () -> store.readKafkaIngress(active.actor(), active.run()),
          (partition, prior, records) ->
              store.acceptKafkaBatch(active.actor(), active.run(), partition, prior, records));
    } catch (RuntimeException failed) {
      consumer.close(Duration.ofSeconds(5));
      throw failed;
    }
  }

  private void settle(Actor actor, Row run) {
    if (binding.autoReleaseDeliveredResults()) {
      // 进程重启或满额重试先处理原确认帧。否则每次签出新工作都可能在额度后方增加未捕获结果。
      for (var proof : store.pendingKafkaCaptures(actor, run)) capture(actor, run, proof);
    }
    int remaining = binding.frameBudget();
    while (remaining > 0 && !Thread.currentThread().isInterrupted()) {
      int count = runtime.advanceKafkaTime(actor, run, Math.min(remaining, binding.dataBatchSize()),
          step -> settleFrame(actor, run, step));
      if (count == 0) break;
      remaining -= count;
    }
    if (Thread.currentThread().isInterrupted()) return;
    // 结果未知、暂时被阻塞或进程中断时，从已确认的持久帧继续寻找未捕获效果。
    for (var proof : store.pendingKafkaCaptures(actor, run)) capture(actor, run, proof);

    if (binding.finishOnEnd() && store.readTimeInput(actor, run).ended()) finish(actor, run);
  }

  private void settleFrame(Actor actor, Row run, RunStartCoordinator.TimeAdvance advance) {
    var step = advance.result();
    if (step.receipt() == null) return;

    var proof = new TimeExecution.Confirmation(step.binding(), step.receipt().frame());
    store.confirmTimeFrame(actor, run, proof.binding(), proof.frame());
    // 业务效果保持原轮次捕获。纯控制帧只做确认，避免重复核对整个发布阶段。
    if (advance.mayEmitBusinessData()) capture(actor, run, proof);
  }

  private void finish(Actor actor, Row run) {
    try {
      runtime.finishTime(actor, run);
    } catch (RunStartException pending) {
      if (!WAITING.contains(pending.code())) throw pending;
    }
  }

  private void capture(Actor actor, Row run, TimeExecution.Confirmation proof) {
    try {
      if (binding.autoReleaseDeliveredResults()) {
        store.captureKafkaTimeFrame(actor, run, proof);
      } else {
        store.captureTimeFrame(actor, run, proof);
      }
    } catch (RunStartException waiting) {
      // 满额帧保留原身份。释放已确认的回执和捕获明细后再重试同一帧，目标队列仍由交付线程推进。
      if (binding.autoReleaseDeliveredResults() && "TIME_EXECUTION_CAPTURE_LIMIT".equals(waiting.code())
          && store.releaseKafkaDeliveredCaptures(actor, run)) {
        store.captureKafkaTimeFrame(actor, run, proof);
        return;
      }
      if (!WAITING.contains(waiting.code())) throw waiting;
    }
  }

  private void diagnostic(String code) {
    if (!code.equals(previousFailure)) LOG.warn("Kafka 来源待推进，原因 {}", code);
    previousFailure = code;
  }

  private void releaseSource() {
    var previous = source;
    source = null;
    intake.clear();
    if (previous != null) previous.close();
  }

  @Override
  public void close() {
    executionExecutor.shutdownNow();
    deliveryExecutor.shutdownNow();
    var open = source;
    if (open != null) open.wakeup();
    // Kafka 客户端保持单线程使用，释放动作由轮询所在的线程执行。
    ingressExecutor.execute(() -> {
      try {
        releaseSource();
      } finally {
        if (admin != null) admin.close(Duration.ofSeconds(5));
      }
    });
    ingressExecutor.shutdown();
  }

  private record Context(Actor actor, Row run) {}
}
