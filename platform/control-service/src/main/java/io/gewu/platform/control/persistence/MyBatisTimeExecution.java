package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.InitialRunAuthority.Snapshot;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.domain.TimeExecution;
import io.gewu.platform.control.domain.TimeExecution.*;
import io.gewu.platform.control.domain.TimeRecovery;
import io.gewu.platform.control.domain.UnitMigration;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionFrame.*;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.StageSpec;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeReplayBase;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.ExecutionRound.Control;
import io.gewu.platform.plan.ExecutionRound.Binding;
import io.gewu.platform.plan.ExecutionRound.FrameRef;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.Timer;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.sdk.StateDescriptor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/** 仍由控制面提交。调用方持有运行父锁，帧、入箱结算、Unit 前沿和审计不可拆开。 */
final class MyBatisTimeExecution {
  private final TimeExecutionMapper mapper;
  private final MyBatisTimeInput input;
  private final MyBatisStageExchange exchange;
  private final boolean independentPositions;
  private final VerifiedTimeFrames verifiedFrames = new VerifiedTimeFrames(2_048, 2L * 1024 * 1024);
  private static final PublicValueJsonCodec VALUES = new PublicValueJsonCodec();
  private static final AppendEventJsonCodec EVENTS = new AppendEventJsonCodec();
  private static final EventRecordJsonCodec STAGE_EVENTS = new EventRecordJsonCodec();
  private static final TimeProfile TIME = TimeProfile.POINT_EVENT_TIME_MS_V1;
  private static final int CHECKPOINT_INTERVAL = 48;
  private static final int CHECKPOINT_VALIDATION_PAGE_SIZE = 16;
  private static final long CHECKPOINT_BYTES = 512L * 1024;
  private static final int MAX_LOOKAHEAD = 32;
  private static final int CAPTURE_FRAME_PAGE_SIZE = 32;

  MyBatisTimeExecution(TimeExecutionMapper mapper, MyBatisTimeInput input) {
    this(mapper, input, null);
  }

  MyBatisTimeExecution(TimeExecutionMapper mapper, MyBatisTimeInput input, MyBatisStageExchange exchange) {
    this(mapper, input, exchange, false);
  }

  MyBatisTimeExecution(TimeExecutionMapper mapper, MyBatisTimeInput input, MyBatisStageExchange exchange,
      boolean independentPositions) {
    this.mapper = Objects.requireNonNull(mapper);
    this.input = Objects.requireNonNull(input);
    this.exchange = exchange;
    this.independentPositions = independentPositions;
  }

  TimeExecutionMapper persistence() { return mapper; }

  EffectProgress effectProgress(Row run) {
    var progress = mapper.effectProgress(run.operationId());
    return progress == null ? new EffectProgress(0, 0, 0) : progress;
  }

  void initializeKafkaCaptureProgress(Row run) {
    // 首次来源登记持有运行父锁。已有执行前沿或持久账目的范围不能被解释为空。
    if ((continuous(run) || staged(run)) && mapper.effectProgress(run.operationId()) == null
        && !mapper.hasExecutionHeads(run.operationId())) {
      changed(mapper.initializeEffectProgress(run.operationId()));
    }
  }

  boolean kafkaCapturesKnownEmpty(Row run) {
    if (!continuous(run) && !staged(run)) return false;

    var progress = mapper.effectProgress(run.operationId());
    return progress != null && progress.uncaptured() == 0;
  }

  void protectCaptureCapacity(Row run, Snapshot authority, int capacity) {
    if (continuous(run) && mapper.captureCount(run.operationId()) >= capacity) {
      checkpoint(run, authority, false, true, () -> recoveryHeads(run, authority.assignments()));
    }
  }

  /** 只有保护前沿覆盖全部候选且效果已捕获时，才能跨 Unit 固定同一来源切点。 */
  void checkpoint(Row run, Snapshot authority, boolean forced) {
    checkpoint(run, authority, forced, false, () -> recoveryHeads(run, authority.assignments()));
  }

  private void checkpoint(Row run, Snapshot authority, boolean forced, boolean pressure, Supplier<List<Head>> stageHeads) {
    if (independentPositions && mapper.hasTimePositionCompletions(run.operationId())) {
      if (forced) throw conflict("TIME_POSITION_COMPLETIONS_PENDING");
      return;
    }
    var heads = stageHeads.get();
    var priorMarks = checkpointMarks(run);
    if (!forced && !pressure) {
      if (heads.stream().noneMatch(head -> {
        var prior = priorMarks.get(head.unitId());
        return head.stateSeq() - (prior == null ? 0 : prior.baseSeq()) >= CHECKPOINT_INTERVAL
            || head.materialBytes() - (prior == null ? 0 : prior.coveredBytes()) >= CHECKPOINT_BYTES;
      })) return;
    }
    boolean protectedCut = effectProgress(run).uncaptured() == 0 && heads.stream()
        .allMatch(head -> head.stateSeq() == head.confirmedSeq()
            && (!forced || (head.pendingDeliveryId() == null
                && (head.completedDeliveryId() == null || input.isSettled(run, head.completedDeliveryId())))));
    if (!protectedCut) {
      if (forced) throw conflict("TIME_RETENTION_CHECKPOINT_PENDING");
      return;
    }

    var owners = new HashMap<UnitBranch, Assignment>();
    for (var owner : authority.assignments()) {
      owners.put(new UnitBranch(owner.stageId(), owner.unitId(), owner.commitBranchId()), owner);
    }
    boolean continuous = continuous(run);
    var reusable = continuous ? validateStableCheckpoints(run, heads, owners, priorMarks) : Set.<UnitBranch>of();
    var cutoff = input.analysisEnd(run);
    for (var head : heads) {
      if (head.stateSeq() == 0) continue;

      var identity = new UnitBranch(head.stageId(), head.unitId(), head.commitBranchId());
      if (reusable.contains(identity)) continue;
      var owner = owners.get(identity);
      if (owner == null) throw conflict("TIME_EXECUTION_RECOVERY_AUTHORITY_MISMATCH");
      var current = history(run, head, continuous, cutoff);
      var saved = current.checkpoint();
      if (coversCurrentHead(saved, head, owner)) continue;

      var anchor = last(current);
      var expected = current.frames().stream()
          .flatMap(frame -> captureRows(run, frame.reference(), frame.outputs()).stream()).toList();
      if (!expected.equals(mapper.capturedBetween(head, current.baseSeq(), Math.incrementExact(head.stateSeq())))) {
        throw conflict("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH");
      }
      var base = new TimeReplayBase(anchor, VALUES.encodeTagged(businessKey(run, head.stageId(), head.unitId(), current)),
          List.copyOf(current.values().values()), current.timers().values().stream()
              .map(cell -> new TimeReplayBase.TimerCell(cell.timer(), cell.active())).toList());
      String payload = WorkerPreparationCodec.write(base);
      if (payload.getBytes(StandardCharsets.UTF_8).length > WorkerPreparationCodec.MAX_BYTES / 2) {
        throw conflict("TIME_EXECUTION_CHECKPOINT_LIMIT");
      }
      mapper.saveCheckpoint(new Checkpoint(run.operationId(), head.stageId(), head.unitId(), anchor.stateSeq(),
          owner.ownerEpoch(), owner.commitBranchId(), head.materialBytes(), current.reclaimedSeq(), payload,
          digest(payload)));
    }
    String payload = WorkerPreparationCodec.write(new CutPositions(input.settledFrontiers(run)));
    mapper.saveReplayCut(new Cut(run.operationId(), payload, digest(payload)));
  }

  private Set<UnitBranch> validateStableCheckpoints(Row run, List<Head> heads, Map<UnitBranch, Assignment> owners,
      Map<String, CheckpointMark> priorMarks) {
    var matched = new LinkedHashMap<UnitBranch, Head>();
    for (var head : heads) {
      var mark = priorMarks.get(head.unitId());
      if (mark != null && mark.baseSeq() == head.stateSeq()) {
        matched.put(new UnitBranch(head.stageId(), head.unitId(), head.commitBranchId()), head);
      }
    }
    var candidates = List.copyOf(matched.values());
    var reusable = new HashSet<UnitBranch>();
    for (int first = 0; first < candidates.size(); first += CHECKPOINT_VALIDATION_PAGE_SIZE) {
      int end = Math.min(first + CHECKPOINT_VALIDATION_PAGE_SIZE, candidates.size());
      var stable = new ArrayList<Checkpoint>();
      for (var base : mapper.checkpointCandidates(run.operationId(), candidates.subList(first, end))) {
        var identity = new UnitBranch(base.stageId(), base.unitId(), base.branchId());
        var head = matched.get(identity);
        if (head != null && coversCurrentHead(base, head, owners.get(identity))) stable.add(base);
      }
      // 每组检查原始帧与分支事实。发现后继记录时由逐 Unit 校验核对完整历史。
      if (stable.isEmpty() || mapper.hasFramesAfterCheckpoints(run.operationId(), stable)
          || mapper.hasBranchesAfterCheckpoints(run.operationId(), stable)) continue;
      for (var base : stable) {
        var identity = new UnitBranch(base.stageId(), base.unitId(), base.branchId());
        var head = matched.get(identity);
        var anchor = readBase(run, head, base).anchor().reference();
        requireHistoryMaterial(head, base.baseSeq(), base.reclaimedSeq(), 0);
        requireHistoryHead(head, base.branchId(), base.coveredBytes(), anchor, anchor);
        reusable.add(identity);
      }
    }
    return reusable;
  }

  private static boolean coversCurrentHead(Checkpoint base, Head head, Assignment owner) {
    return base != null && owner != null && base.baseSeq() == head.stateSeq()
        && base.ownerEpoch() == owner.ownerEpoch() && base.branchId().equals(owner.commitBranchId());
  }

  Map<String, Long> checkpointSettled(Row run) {
    if (!continuous(run)) return Map.of();
    var cut = mapper.replayCut(run.operationId());
    if (cut == null) return Map.of();
    if (!digest(cut.payload()).equals(cut.digest())) throw conflict("TIME_EXECUTION_CHECKPOINT_CUT_MISMATCH");
    return WorkerPreparationCodec.read(cut.payload().getBytes(StandardCharsets.UTF_8), CutPositions.class).settled();
  }

  String recoveryDigest(Row run, Map<String, ExecutionRound.Input> processed) {
    var arrived = independentPositions ? mapper.timePositionCompletions(run.operationId(), TimeExecution.MAX_UNIT_FRAMES + 1)
        : List.<PositionCompletion>of();
    if (arrived.size() > TimeExecution.MAX_UNIT_FRAMES) throw conflict("TIME_POSITION_COMPLETION_RECOVERY_LIMIT");
    var sourceCompletions = new HashMap<String, PositionCompletion>();
    for (var completion : arrived) {
      if (processed != null) {
        var proven = completionFrame(run, completion, false).round().input();
        if (completion.channel().equals("SOURCE")) {
          input.requireRecoveryInput(run, proven);
        } else {
          exchange().requireReplay(run, proven);
        }
      }
      if ("SOURCE".equals(completion.channel()) && sourceCompletions.put(completion.deliveryId(), completion) != null) {
        throw conflict("TIME_POSITION_COMPLETION_MISMATCH");
      }
    }
    String admitted = input.recoveryBasis(run, processed, checkpointSettled(run), sourceCompletions);
    if (!arrived.isEmpty()) admitted = digest(WorkerPreparationCodec.write(List.of(admitted, arrived)));
    if (staged(run)) {
      return digest(WorkerPreparationCodec.write(List.of(admitted, exchange().recoveryDigest(run, boundedStage(run)))));
    }
    if (!continuous(run)) return admitted;
    // 候选核验期间采用同一组已固定的基点与输入证据，基点更换不能借用旧决定。
    var checkpoints = mapper.checkpoints(run.operationId()).stream()
        .map(base -> List.of(base.stageId(), base.unitId(), base.branchId(), base.baseSeq(),
            base.ownerEpoch(), base.digest())).toList();
    return digest(WorkerPreparationCodec.write(List.of(admitted, checkpoints)));
  }

  List<Checkpoint> checkpoints(Row run, Snapshot authority) {
    var heads = recoveryHeads(run, authority.assignments()).stream().map(Head::unitId).collect(java.util.stream.Collectors.toSet());
    var checkpoints = mapper.checkpoints(run.operationId());
    if (checkpoints.stream().anyMatch(base -> !heads.contains(base.unitId()))) throw conflict("TIME_EXECUTION_CHECKPOINT_BINDING_MISMATCH");
    return checkpoints;
  }

  private Map<String, CheckpointMark> checkpointMarks(Row run) {
    var marks = new HashMap<String, CheckpointMark>();
    for (var mark : mapper.checkpointMarks(run.operationId())) marks.put(mark.unitId(), mark);
    return marks;
  }

  long pruneFrames(Row run, Checkpoint checkpoint) {
    var head = mapper.head(run.operationId(), checkpoint.stageId(), checkpoint.unitId());
    // 阶段已确认完成旧 W；清理原原因后下轮不会尝试重发或重复结算旧来源位置。
    if (head.completedDeliveryId() != null) changed(mapper.clearCompletedProgress(head));
    return pruneFrames(head, checkpoint);
  }

  void clearReleasedSourceControls(Row run, List<String> deliveries) {
    if (mapper.hasPendingControl(run.operationId(), deliveries)) throw conflict("TIME_RETENTION_CHECKPOINT_PENDING");
    // 原来源控制材料和指向它的已完成原因同事务清理，其他 Lane 的控制原因保持可读。
    mapper.clearCompletedControls(run.operationId(), deliveries);
  }

  boolean hasUnreclaimedFrames(Row run) {
    return mapper.hasUnreclaimedCheckpoints(run.operationId());
  }

  List<Checkpoint> unreclaimedCheckpoints(Row run, int limit) {
    return mapper.unreclaimedCheckpoints(run.operationId(), limit);
  }

  long pruneCertifiedFrames(Row run, Assignment owner, Checkpoint checkpoint) {
    var head = head(run, owner);
    // 物理清理晚于切点发布。重新核对当前提交分支、基点和保留帧，旧任务不能沿已失效归属清理。
    history(run, head);
    return pruneFrames(head, checkpoint);
  }

  private long pruneFrames(Head head, Checkpoint checkpoint) {
    int deleted = 0;
    if (checkpoint.baseSeq() > checkpoint.reclaimedSeq()) {
      deleted = mapper.deleteFramesThrough(checkpoint);
      if (deleted != checkpoint.baseSeq() - checkpoint.reclaimedSeq()) {
        throw conflict("TIME_EXECUTION_CHECKPOINT_PREFIX_MISSING");
      }
      changed(mapper.pruneHead(head, checkpoint.coveredBytes()));
      changed(mapper.markFramesReclaimed(checkpoint));
      mapper.deleteBranchesThrough(checkpoint);
    }
    return deleted;
  }

  long pruneCaptures(Row run, Checkpoint checkpoint) {
    var head = mapper.head(run.operationId(), checkpoint.stageId(), checkpoint.unitId());
    var released = mapper.captureRelease(head);
    if (released != null) {
      requireCaptureRelease(released, checkpoint);
      if (released.releasedThrough() == checkpoint.baseSeq()) return 0;
    }
    // 连续前缀在基点建立时已经证明全部捕获。先记录处置前沿，和明细删除、Outbox 确认同事务提交。
    mapper.saveCaptureRelease(checkpoint);
    int count = mapper.deleteCapturesThrough(checkpoint);
    if (count > 0) changed(mapper.incrementReleased(run.operationId(), count));
    return count;
  }

  Retention retention(Row run, Snapshot authority, boolean deliveryPending) {
    var marks = checkpointMarks(run);
    var units = recoveryHeads(run, authority.assignments()).stream().map(head -> {
      var base = marks.get(head.unitId());
      return new RetainedUnit(head.unitId(), head.stateSeq(), head.confirmedSeq(),
          base == null ? 0 : base.baseSeq(), base == null ? 0 : base.reclaimedSeq(), head.materialBytes());
    }).toList();
    return new Retention(run.runScope(), run.runSpecFingerprint(), input.retention(run), units, effectProgress(run), deliveryPending);
  }

  record Committed(Receipt receipt, boolean created) {}
  record Confirmed(Receipt receipt, boolean advanced) {}
  private record TimerKey(String node, String name) {
    static TimerKey of(Timer timer) { return new TimerKey(timer.nodeId().value(), timer.timerName().value()); }
  }
  private record TimerSlot(Timer timer, boolean active) {}
  private record History(List<ExecutionFrame> frames, FrameRef confirmed, Map<TimerKey, TimerSlot> timers,
      TimeReplayBase base, Map<StateKey, StateChange> values, Checkpoint checkpoint) {
    long baseSeq() { return base == null ? 0 : base.anchor().stateSeq(); }
    long reclaimedSeq() { return checkpoint == null ? 0 : checkpoint.reclaimedSeq(); }
  }
  private record Transition(String pendingLane, String pendingDelivery, String completedDelivery,
      String outputDependency, DeliveryProof settle) {}

  /** 外部 Lane 与内部交换各自持久化，通过同一套执行轮次和回执提交。 */
  record DeliveryProof(MyBatisTimeInput.Settlement source, MyBatisStageExchange.Settlement routed) {
    ExecutionRound.Input input() { return source == null ? routed.input() : source.material().request().input(); }
    boolean finalInput() { return source == null ? routed.terminal() != null : source.finalInput(); }
    TimestampValue previousWatermark() {
      return timestamp(source == null ? routed.before().settledWatermark() : source.binding().safeWatermarkMillis());
    }
    TimestampValue target() {
      if (source != null) return progressTarget(source);

      // 普通交换在第一条 W 之前可以只有 DATA，缺失水位保持为 null，不妨碍当前数据结算。
      if (routed.terminal() == null) return timestamp(routed.after().settledWatermark());
      return timestamp(routed.terminal().targetMillis());
    }
    TimestampValue terminalBoundary() {
      if (!finalInput()) return null;
      return timestamp(source == null ? routed.terminal().analysisEndMillis() : source.range().endMillis());
    }
    LaneProgress progress() {
      if (source != null) {
        var lane = source.after();
        return new LaneProgress(new Identity(lane.laneId()), new Revision(source.binding().dependencyRevision()),
            lane.admitted(), lane.settled());
      }
      var lane = routed.after();
      return new LaneProgress(new Identity(lane.exchangeId()), new Revision("1"), lane.admitted(), lane.settled());
    }
    String channel() { return source == null ? "EXCHANGE" : "SOURCE"; }
    long beforePosition() { return source == null ? routed.before().settled() : source.before().settled(); }
    long position() { return input().position().laneSequence(); }
    String lane() { return input().position().laneId().value(); }
    boolean ahead() { return position() > beforePosition() + 1; }
  }

  record Selection(TimeExecutionWork work, boolean sourceSettled, Confirmation committed,
      List<TimeExecutionWork> following) {
    Selection(TimeExecutionWork work, boolean sourceSettled) {
      this(work, sourceSettled, null, List.of());
    }
  }

  private Confirmation nextUnconfirmed(Row run, Snapshot authority, Map<String, Head> heads) {
    for (var owner : authority.assignments()) {
      var head = heads.get(owner.unitId());
      if (head != null && head.stateSeq() > head.confirmedSeq()) {
        var binding = binding(run, owner);
        requireAuthority(run, authority, binding);
        var history = history(run, head);
        return new Confirmation(binding,
            history.frames().get(Math.toIntExact(head.confirmedSeq() - history.baseSeq())).reference());
      }
    }
    return null;
  }

  Selection select(Row run, Snapshot authority, Function<InitialUnitPreparation.Unit, Assignment> assign, int batchLimit) {
    var gate = authority.gate();
    if (gate == null || run.phase() != Phase.PREPARED) throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stages = new ArrayList<>(operatorStages(plan));
    if (batchLimit > 1 && !independentPositions && !staged(plan) && stages.size() == 1
        && SamplePlanAdmission.usesContinuousTime(plan) && Gate.RUNNING.equals(gate.mode())
        && authority.assignments().stream().allMatch(owner ->
            Assignment.ARMED.equals(owner.state()) && owner.ownerEpoch() == 1 && gate.usesInitialWorker(owner))) {
      var stage = stages.get(0);
      // 运行父锁内先检查整个阶段是否有优先责任。恢复确认、水位线续轮和周期基点继续走全量核对。
      if (!mapper.hasHeadRequiringStageSelection(run.operationId(), stage.stageId().value(),
          CHECKPOINT_INTERVAL, CHECKPOINT_BYTES)) {
        var available = pending(run, plan, stage);
        if (!available.isEmpty() && available.stream().allMatch(proof -> proof.input().kind() == Kind.DATA)) {
          var owners = new HashMap<String, Assignment>();
          for (var owner : authority.assignments()) owners.put(owner.unitId(), owner);

          // 仅按当前批次涉及的 Unit 读取前沿。新键和已有键都须校验本次执行分支。
          return selectData(run, authority, assign, plan, stage, available.get(0),
              owners::get, ids -> {
                var heads = new HashMap<String, Head>();
                for (var head : mapper.unitHeads(run.operationId(), stage.stageId().value(), ids)) {
                  heads.put(head.unitId(), head);
                }
                return heads;
              }, true, batchLimit);
        }
      }
    }

    // 使用同一运行父锁内读出的前沿，恢复确认、建立基点和本次签出看到相同的 Unit 提交分支。
    var byStage = recoveryHeadsByStage(run, stages, authority.assignments());
    var heads = byStage.values().stream().flatMap(List::stream).toList();
    var byUnit = new HashMap<String, Head>();
    for (var head : heads) byUnit.put(head.unitId(), head);
    var committed = nextUnconfirmed(run, authority, byUnit);
    if (committed != null) return new Selection(null, false, committed, List.of());

    // 已保护的序号和字节数均非负。总量未达门槛时，本轮的周期基点也不可能成熟。
    if (SamplePlanAdmission.usesContinuousTime(plan) && heads.stream().anyMatch(head ->
        head.stateSeq() >= CHECKPOINT_INTERVAL || head.materialBytes() >= CHECKPOINT_BYTES)) {
      checkpoint(run, authority, false, false, () -> heads);
    }

    if (!Gate.RUNNING.equals(gate.mode()) && !Gate.DRAINING.equals(gate.mode())) {
      throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
    }
    // 已接管的下游责任优先结算，避免在上游持续追加时长期等待。
    java.util.Collections.reverse(stages);
    for (var stage : stages) {
      var selection = selectStage(run, authority, assign, plan, stage, byStage.get(stage.stageId().value()), byUnit,
          batchLimit);
      if (selection.work() != null || selection.sourceSettled()) return selection;
    }
    return new Selection(null, false);
  }

  private Selection selectStage(Row run, Snapshot authority, Function<InitialUnitPreparation.Unit, Assignment> assign,
      ExecutionPlan plan, StageSpec operatorStage, List<Head> heads, Map<String, Head> byUnit, int batchLimit) {
    var stage = operatorStage.stageId();
    var gate = authority.gate();
    var units = authority.assignments().stream().filter(owner -> stage.value().equals(owner.stageId())
        && Assignment.ARMED.equals(owner.state())).sorted(Comparator.comparing(Assignment::unitId)).toList();

    // 一次阶段推进先完成原原因。没有前驱帧的首条 DATA 仍可从 Lane 重取并按相同键路由。
    var pending = heads.stream().filter(head -> head.pendingDeliveryId() != null).findFirst().orElse(null);
    if (pending == null) {
      // 同一阶段的多个 Unit 可引用同一条水位线。运行父锁内只查一次该输入的结算事实。
      var settledCauses = new HashMap<String, Boolean>();
      pending = heads.stream().filter(head -> head.completedDeliveryId() != null
          && !settledCauses.computeIfAbsent(head.completedDeliveryId(), cause -> settled(run, cause)))
          .findFirst().orElse(null);
    }
    if (pending != null) return continueWatermark(run, authority, units, heads, pending, byUnit);

    var fenced = authority.assignments().stream().filter(owner -> stage.value().equals(owner.stageId())
        && Assignment.REVOKED.equals(owner.state())).map(Assignment::unitId)
        .collect(java.util.stream.Collectors.toSet());
    var currentHeads = pending(run, plan, operatorStage);
    if (independentPositions) {
      for (var candidate : currentHeads) {
        var completed = recordedPositions(run, candidate, 1).stream().findFirst().orElse(null);
        if (completed == null) continue;
        closePositionGap(run, candidate, completed);
        return new Selection(null, true);
      }
    }
    var available = new ArrayList<DeliveryProof>();
    for (var first : currentHeads) {
      if (fenced.isEmpty()) {
        available.add(first);
      } else if (first.input().kind() == Kind.DATA) {
        if (!belongsToFencedUnit(run, gate, operatorStage, first, fenced)) {
          available.add(first);
        } else if (independentPositions) {
          var done = recordedPositions(run, first, MAX_LOOKAHEAD).stream().map(PositionCompletion::lanePosition)
              .collect(java.util.stream.Collectors.toSet());
          lookAhead(first).stream().filter(candidate -> !done.contains(candidate.position())
              && !belongsToFencedUnit(run, gate, operatorStage, candidate, fenced)).findFirst().ifPresent(available::add);
        }
      }
    }
    if (available.isEmpty()) return new Selection(null, false);
    var proof = available.stream().filter(item -> item.input().kind() == Kind.DATA)
        .findFirst().orElse(available.get(0));
    var envelope = proof.input();
    if (envelope.kind() == Kind.DATA) {
      return selectData(run, authority, assign, plan, operatorStage, proof,
          id -> units.stream().filter(owner -> id.equals(owner.unitId())).findFirst().orElse(null),
          ids -> byUnit, fenced.isEmpty(), batchLimit);
    }

    if (staged(plan) && !proof.finalInput() && Objects.equals(proof.target(), proof.previousWatermark())) {
      // 来源 Lane 可以前进而安全 W 保持原值。只结算该输入，避免新到键用历史 W 建立虚假发布批。
      apply(proof);
      return new Selection(null, true);
    }

    if (units.isEmpty()) {
      var target = proof.target();
      apply(proof);
      if (staged(plan) && target != null && !target.equals(proof.previousWatermark())) {
        var cause = envelope.deliveryId().value();
        if (proof.finalInput()) {
          var evidence = digest("empty-stage-end\n" + stage.value() + "\n" + WorkerPreparationCodec.write(envelope));
          propagateEnd(run, plan, stage, evidence, cause, proof.terminalBoundary(), target, 0);
        } else {
          propagateWatermark(run, plan, stage, digest("empty-stage\n" + stage.value() + "\n" + cause), cause, target, 0);
        }
      }
      return new Selection(null, true);
    }
    var owner = units.get(0);
    var current = history(run, checkedHead(run, owner, byUnit.get(owner.unitId())));
    return new Selection(inputWork(run, owner, current, proof, businessKey(run, owner.stageId(), owner.unitId(), current)), false);
  }

  private record DataWork(Assignment owner, DeliveryProof proof, PublicValue key) {}

  private Selection selectData(Row run, Snapshot authority, Function<InitialUnitPreparation.Unit, Assignment> assign,
      ExecutionPlan plan, StageSpec stage, DeliveryProof proof, Function<String, Assignment> existingOwner,
      Function<List<String>, Map<String, Head>> readHeads, boolean unfenced, int batchLimit) {
    var event = STAGE_EVENTS.decode(proof.input().eventPayload());
    var fixedKeys = FixedTimeUnitKeys.keys(plan, stage);
    String discard = dataDiscard(stage, proof, event, fixedKeys, staged(plan));
    if (discard != null) {
      if (proof.source() == null) throw conflict("STAGE_EXCHANGE_INPUT_CONTRACT_OR_PROGRESS_VIOLATION");
      if (proof.ahead()) return new Selection(null, false);
      input.discard(proof.source(), discard);
      return new Selection(null, true);
    }

    var gate = authority.gate();
    var unit = inputUnit(run, gate, stage, event.entityKey());
    var owner = existingOwner.apply(unit.unitId());
    if (owner == null) owner = assign.apply(unit);
    var candidates = new ArrayList<DataWork>();
    candidates.add(new DataWork(owner, proof, event.entityKey()));
    if (batchLimit > 1 && !independentPositions && !staged(plan) && proof.source() != null
        && unfenced && Gate.RUNNING.equals(gate.mode()) && gate.usesInitialWorker(owner)) {
      candidates.addAll(followingData(run, authority, assign, stage, proof.source(), owner.unitId(),
          fixedKeys, batchLimit - 1));
    }

    var heads = readHeads.apply(candidates.stream().map(item -> item.owner().unitId()).toList());
    var works = new ArrayList<TimeExecutionWork>();
    for (var item : candidates) {
      var current = history(run, checkedHead(run, item.owner(), heads.get(item.owner().unitId())));
      works.add(inputWork(run, item.owner(), current, item.proof(), item.key()));
    }
    return new Selection(works.get(0), false, null, List.copyOf(works.subList(1, works.size())));
  }

  private List<DataWork> followingData(Row run, Snapshot authority,
      Function<InitialUnitPreparation.Unit, Assignment> assign, StageSpec stage,
      MyBatisTimeInput.Settlement first, String firstUnit, List<PublicValue.TextValue> fixedKeys, int limit) {
    var seen = new HashSet<String>();
    seen.add(firstUnit);
    var following = new ArrayList<DataWork>();
    for (var source : input.followingBatchData(first, limit)) {
      var proof = new DeliveryProof(source, null);
      var event = STAGE_EVENTS.decode(proof.input().eventPayload());
      var unit = inputUnit(run, authority.gate(), stage, event.entityKey());
      // 同一 Unit 的后继需要上一帧的真实结果。丢弃也由正常签出记录，不在候选批次内跳过位置。
      if (!seen.add(unit.unitId()) || dataDiscard(stage, proof, event, fixedKeys, false) != null) break;
      var owner = authority.assignments().stream().filter(item -> item.unitId().equals(unit.unitId()))
          .findFirst().orElseGet(() -> assign.apply(unit));
      if (!authority.gate().usesInitialWorker(owner)) break;

      following.add(new DataWork(owner, proof, event.entityKey()));
    }
    return List.copyOf(following);
  }

  private static String dataDiscard(StageSpec stage, DeliveryProof proof, EventRecord event,
      List<PublicValue.TextValue> fixedKeys, boolean staged) {
    var time = event.eventTime().instant().toEpochMilli();
    var range = proof.source() == null ? null : proof.source().range();
    if (InputProgress.outsideAnalysisRange(stage.demands().time().profile(), event.recordKind(), range, time)) {
      return "OUTSIDE_ANALYSIS_RANGE";
    }
    if (!staged && event.quality().flags().contains("BAD")) return "BAD_QUALITY";
    var previous = proof.previousWatermark();
    if (previous != null && time < previous.instant().toEpochMilli()) return "LATE";
    return !fixedKeys.isEmpty() && !fixedKeys.contains(event.entityKey()) ? "KEY_NOT_IN_FIXED_RELATION" : null;
  }

  private static InitialUnitPreparation.Unit inputUnit(Row run, Gate gate, StageSpec stage, PublicValue key) {
    var domain = stage.demands().partition().keyDomain();
    if (domain == null) throw conflict("TIME_EXECUTION_STAGE_CONTRACT_MISMATCH");
    return InitialUnitPreparation.Unit.keyed(run.runScope(), run.runId(), stage.stageId().value(), "OPERATOR",
        gate.workerId(), gate.sessionId(), domain.value(), SampleState.key(domain.value(), key));
  }

  private static boolean belongsToFencedUnit(Row run, Gate gate, StageSpec stage, DeliveryProof proof,
      java.util.Set<String> fenced) {
    var key = STAGE_EVENTS.decode(proof.input().eventPayload()).entityKey();
    return fenced.contains(inputUnit(run, gate, stage, key).unitId());
  }

  private List<DeliveryProof> lookAhead(DeliveryProof head) {
    if (head.source() != null) {
      return input.lookAhead(head.source(), MAX_LOOKAHEAD).stream().map(proof -> new DeliveryProof(proof, null)).toList();
    }
    return exchange().lookAhead(head.routed(), MAX_LOOKAHEAD).stream().map(proof -> new DeliveryProof(null, proof)).toList();
  }

  private List<PositionCompletion> recordedPositions(Row run, DeliveryProof head, int span) {
    long prior = head.beforePosition();
    return mapper.completedTimePositions(run.operationId(), head.channel(), head.lane(), prior, prior + span);
  }

  private void closePositionGap(Row run, DeliveryProof production, PositionCompletion completion) {
    if (!production.input().deliveryId().value().equals(completion.deliveryId())
        || production.position() != completion.lanePosition() || production.input().kind() != Kind.DATA) {
      throw conflict("TIME_POSITION_COMPLETION_MISMATCH");
    }
    if (!production.input().equals(completionFrame(run, completion, true).round().input())) {
      throw conflict("TIME_POSITION_COMPLETION_MISMATCH");
    }

    // 前序缺口闭合后只推进接入或交换游标。业务结果随原帧保留，不重放回调。
    apply(production);
    changed(mapper.releaseTimePositionCompletion(completion));
  }

  private ExecutionFrame completionFrame(Row run, PositionCompletion completion, boolean requireConfirmed) {
    var head = mapper.head(run.operationId(), completion.stageId(), completion.unitId());
    var stored = head == null ? null : mapper.frameAt(head, completion.stateSequence());
    if (stored == null || requireConfirmed && head.confirmedSeq() < completion.stateSequence()
        || !stored.frameDigest().equals(completion.frameDigest())) throw conflict("TIME_POSITION_COMPLETION_MISMATCH");
    var frame = stored.frame();
    var input = frame.round().input();
    if (frame.round().kind() != Kind.DATA || !completion.deliveryId().equals(input.deliveryId().value())
        || !completion.laneId().equals(input.position().laneId().value())
        || completion.lanePosition() != input.position().laneSequence()) {
      throw conflict("TIME_POSITION_COMPLETION_MISMATCH");
    }
    return frame;
  }

  UnitMigration.Cut migrationCut(Row run, Assignment source) {
    var head = head(run, source);
    if (head.stateSeq() == 0 || head.stateSeq() != head.confirmedSeq()
        || mapper.stageHeads(run.operationId(), source.stageId()).stream().anyMatch(candidate ->
            candidate.pendingDeliveryId() != null || candidate.completedDeliveryId() != null
                && !settled(run, candidate.completedDeliveryId()))) {
      throw conflict("UNIT_MIGRATION_FRONTIER_NOT_SETTLED");
    }
    var history = history(run, head);
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stage = MyBatisStageExchange.stage(plan, new Identity(source.stageId()));
    var exchangeCut = staged(plan) && !MyBatisStageExchange.ingress(plan, stage)
        ? exchange().settledCut(run, MyBatisStageExchange.incoming(plan, stage.stageId())) : Map.<String, Long>of();
    return new UnitMigration.Cut(history.confirmed(), input.settledFrontiers(run), exchangeCut);
  }

  Head migrationHead(Row run, Assignment source) {
    var head = head(run, source);
    // 即使目标已握有正确摘要，也要重新核验控制库仍保管完整的权威前缀。
    history(run, head);
    return head;
  }

  TimeUnitPreparation.Copy migrationCopy(Row run, Assignment source, String migrationId, FrameRef after, FrameRef upper) {
    var history = history(run, head(run, source));
    if (history.confirmed() == null) throw conflict("UNIT_MIGRATION_FRONTIER_NOT_SETTLED");
    var end = upper == null ? history.confirmed() : upper;
    if (end.stateSeq() > history.confirmed().stateSeq() || !end.sameUnit(binding(run, source))) {
      throw conflict("UNIT_MIGRATION_COPY_FRONTIER_MISMATCH");
    }
    long afterSequence = after == null ? history.baseSeq() : after.stateSeq();
    if (after != null) requireFrame(head(run, source), history, after);
    if (after != null && after.equals(end)) return null;
    if (afterSequence < history.baseSeq() || afterSequence > end.stateSeq()) {
      throw conflict("UNIT_MIGRATION_COPY_FRONTIER_MISMATCH");
    }

    int from = Math.toIntExact(afterSequence - history.baseSeq());
    int to = Math.min(from + TimeUnitPreparation.MAX_FRAMES, Math.toIntExact(end.stateSeq() - history.baseSeq()));
    var base = after == null ? history.base() : null;
    var key = businessKey(run, source.stageId(), source.unitId(), history);
    var sourceBinding = binding(run, source);
    long revision = Assignment.REVOKED.equals(source.state()) ? source.assignmentRevision() - 1 : source.assignmentRevision();
    while (to > from || (base != null && (upper == null || upper.equals(base.anchor().reference())))) {
      var frames = history.frames().subList(from, to);
      var through = frames.isEmpty() ? base.anchor().reference() : frames.get(frames.size() - 1).reference();
      if (upper != null && !upper.equals(through)) throw conflict("UNIT_MIGRATION_COPY_FRONTIER_MISMATCH");
      var copy = new TimeUnitPreparation.Copy(new Identity(migrationId), sourceBinding, VALUES.encodeTagged(key),
          after, base, frames, through, revision);
      // 保留外层签发身份的空间，避免批准目标端无法接收的批次。
      if (WorkerPreparationCodec.write(copy).getBytes(StandardCharsets.UTF_8).length <= WorkerPreparationCodec.MAX_BYTES - 8192) {
        return copy;
      }
      if (upper != null || to == from) break;
      to = from + (to - from) / 2;
    }
    throw conflict("UNIT_MIGRATION_COPY_FRAME_EXCEEDS_LIMIT");
  }

  private Selection continueWatermark(Row run, Snapshot authority, List<Assignment> units, List<Head> heads, Head trigger,
      Map<String, Head> byUnit) {
    var cause = trigger.pendingDeliveryId() == null ? trigger.completedDeliveryId() : trigger.pendingDeliveryId();
    var completedUnits = new HashSet<String>();
    for (var head : heads) {
      if (cause.equals(head.completedDeliveryId())) completedUnits.add(head.unitId());
    }
    var owner = units.stream().filter(unit -> !completedUnits.contains(unit.unitId())).findFirst()
        .orElseThrow(() -> conflict("TIME_EXECUTION_STAGE_WATERMARK_PENDING"));
    var head = checkedHead(run, owner, byUnit.get(owner.unitId()));
    var current = history(run, head);
    var key = businessKey(run, owner.stageId(), owner.unitId(), current);
    if (head.pendingDeliveryId() == null) {
      var causeLane = trigger.pendingLaneId() == null ? null : trigger.pendingLaneId();
      var proof = proof(run, owner.stageId(), causeLane, cause);
      return new Selection(inputWork(run, owner, current, proof, key), false);
    }
    var prior = last(current);
    var target = prior.progress().pending();
    var binding = binding(run, owner);
    var proof = proof(run, owner.stageId(), head.pendingLaneId(), cause);
    var cutoff = input.analysisEnd(run);
    var timer = prior.progress().step() == WatermarkStep.TIMERS_PENDING
        ? firstDue(current.timers(), TIME.timerBoundary(target, cutoff)) : null;
    if (timer != null) {
      var round = round(binding, prior, target, null, timer, null);
      return new Selection(new TimeExecutionWork(round, VALUES.encodeTagged(key), current.frames(), null, List.of(),
          null, cutoff, current.base()), false);
    }
    var kind = prior.progress().step() == WatermarkStep.CALLBACK_PENDING ? Kind.WATERMARK_CALLBACK
        : proof.finalInput() ? Kind.FINALIZE : Kind.PUBLISH_WATERMARK;
    var round = round(binding, prior, target, null, null,
        new Control(kind, new Identity(cause), target, kind == Kind.FINALIZE ? proof.terminalBoundary() : null));
    var settlement = kind != Kind.WATERMARK_CALLBACK && allStageUnitsPublished(authority, head, cause, heads) ? proof : null;
    return new Selection(new TimeExecutionWork(round, VALUES.encodeTagged(key), current.frames(), null,
        expectedLaneProgress(settlement), null, cutoff, current.base()), false);
  }

  private List<DeliveryProof> pending(Row run, ExecutionPlan plan, StageSpec stage) {
    if (!staged(plan) || MyBatisStageExchange.ingress(plan, stage)) {
      return input.pendingHeads(run).stream().map(material -> new DeliveryProof(material, null)).toList();
    }
    var next = exchange().head(run, MyBatisStageExchange.incoming(plan, stage.stageId()));
    if (next != null && next.terminal() != null && (!SamplePlanAdmission.usesBoundedStageTime(plan)
        || !Objects.equals(timestamp(next.terminal().analysisEndMillis()), input.analysisEnd(run)))) {
      throw conflict("STAGE_EXCHANGE_END_BOUNDARY_MISMATCH");
    }
    return next == null ? List.of() : List.of(new DeliveryProof(null, next));
  }

  private DeliveryProof proof(Row run, String stageId, String lane, String cause) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stage = MyBatisStageExchange.stage(plan, new Identity(stageId));
    if ((!staged(plan) || MyBatisStageExchange.ingress(plan, stage)) && lane != null) {
      return new DeliveryProof(input.previewSettlement(run, lane, cause), null);
    }
    return pending(run, plan, stage).stream()
        .filter(item -> cause.equals(item.input().deliveryId().value())
            && (lane == null || lane.equals(item.input().position().laneId().value())))
        .findFirst().orElseThrow(() -> conflict("TIME_INPUT_MATERIAL_NOT_FOUND"));
  }

  private DeliveryProof dataProof(Row run, Snapshot authority, Head unit, ExecutionRound.Input record) {
    String stageId = unit.stageId();
    if (!independentPositions) return proof(run, stageId, record.position().laneId().value(), record.deliveryId().value());
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stage = MyBatisStageExchange.stage(plan, new Identity(stageId));
    var key = STAGE_EVENTS.decode(record.eventPayload()).entityKey();
    if (!unit.unitId().equals(inputUnit(run, authority.gate(), stage, key).unitId())) {
      throw conflict("TIME_INPUT_UNIT_ROUTING_MISMATCH");
    }
    var head = pending(run, plan, stage).stream().filter(item -> item.lane().equals(record.position().laneId().value()))
        .findFirst().orElseThrow(() -> conflict("TIME_INPUT_MATERIAL_NOT_FOUND"));
    if (head.input().equals(record)) return head;
    var prefix = lookAhead(head);
    var candidate = prefix.stream().filter(item -> item.input().equals(record))
        .findFirst().orElseThrow(() -> conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER"));
    var completed = recordedPositions(run, head, MAX_LOOKAHEAD).stream().map(PositionCompletion::lanePosition)
        .collect(java.util.stream.Collectors.toSet());
    if (completed.contains(candidate.position())) {
      throw conflict("TIME_POSITION_ALREADY_COMPLETED");
    }
    if (key.equals(STAGE_EVENTS.decode(head.input().eventPayload()).entityKey())
        || prefix.stream().anyMatch(item -> item.position() < candidate.position() && !completed.contains(item.position())
            && key.equals(STAGE_EVENTS.decode(item.input().eventPayload()).entityKey()))) {
      throw conflict("TIME_INPUT_UNIT_PREDECESSOR_PENDING");
    }
    return candidate;
  }

  private void apply(DeliveryProof proof) {
    if (proof.source() == null) exchange().settle(proof.routed());
    else input.applySettlement(proof.source());
  }

  private boolean settled(Row run, String cause) {
    return input.isSettled(run, cause) || (staged(run) && exchange().settled(run, cause));
  }

  private static List<StageSpec> operatorStages(ExecutionPlan plan) {
    if (staged(plan)) return MyBatisStageExchange.operatorStages(plan);
    var route = SampleRound.Route.from(plan);
    if (!route.keyed()) throw conflict("TIME_EXECUTION_STAGE_CONTRACT_MISMATCH");
    return List.of(route.stage());
  }

  private MyBatisStageExchange exchange() {
    if (exchange == null) throw conflict("STAGE_EXCHANGE_NOT_CONFIGURED");
    return exchange;
  }

  private TimeExecutionWork inputWork(Row run, Assignment owner, History history,
      DeliveryProof proof, PublicValue key) {
    var incoming = proof.input();
    var prior = last(history);
    var published = prior == null || prior.progress() == null ? null : prior.progress().published();
    var proposed = proof.target();
    var advance = incoming.kind() != Kind.DATA && proposed != null
        && (published == null || proposed.instant().isAfter(published.instant()));
    var observed = incoming.kind() == Kind.DATA ? STAGE_EVENTS.decode(incoming.eventPayload()).eventTime()
        : proposed == null ? new TimestampValue(0, 0) : proposed;
    // 受控事件时间运行仅使用可从原输入重建的时钟观察值，重试不会读当前墙钟。
    var round = round(binding(run, owner), prior, observed, incoming, null, null);
    var cutoff = input.analysisEnd(run);
    return new TimeExecutionWork(round, VALUES.encodeTagged(key), history.frames(), advance ? proposed : null,
        advance ? List.of() : expectedLaneProgress(proof), proof.terminalBoundary(), cutoff, history.base());
  }

  private static Binding binding(Row run, Assignment owner) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stage = MyBatisStageExchange.stage(plan, new Identity(owner.stageId()));
    return new Binding(new Identity(run.runId()), new Identity(run.runScope()), new Identity(owner.stageId()),
        new Identity(owner.unitId()), new Identity(owner.commitBranchId()), owner.ownerEpoch(), new Identity(owner.permitId()),
        new PackageDigest(run.runSpecFingerprint()), stage.demands().time().profile());
  }

  private static PublicValue businessKey(Row run, String stageId, String unitId, History history) {
    if (history.base() != null) return VALUES.decodeTagged(history.base().businessKey());
    return history.frames().stream().map(ExecutionFrame::round).filter(round -> round.kind() == Kind.DATA)
        .map(round -> STAGE_EVENTS.decode(round.input().eventPayload()).entityKey()).findFirst()
        .orElseGet(() -> FixedTimeUnitKeys.restore(run, stageId, unitId));
  }

  private static ExecutionFrame last(History history) {
    return history.frames().isEmpty() ? (history.base() == null ? null : history.base().anchor())
        : history.frames().get(history.frames().size() - 1);
  }

  private static long nextRound(ExecutionFrame prior) {
    return prior == null ? 1 : Math.incrementExact(prior.round().unitSequence());
  }

  private static ExecutionRound round(Binding binding, ExecutionFrame predecessor, TimestampValue observed,
      ExecutionRound.Input input, Timer timer, Control control) {
    var ref = predecessor == null ? null : predecessor.reference();
    long sequence = nextRound(predecessor);
    if (ref != null && !ref.commitBranchId().equals(binding.commitBranchId())) {
      return ExecutionRound.afterRecovery(binding, sequence, ref, observed, input, timer, control);
    }
    if (input != null) return ExecutionRound.input(binding, sequence, ref, observed, input);
    if (timer != null) return ExecutionRound.timer(binding, sequence, ref, observed, timer);
    return ExecutionRound.control(binding, sequence, ref, observed, control);
  }

  Committed commit(Row run, Snapshot authority, TimeExecutionWork work, ExecutionFrame candidate,
      CommitPermit permit, java.util.function.LongSupplier databaseMillis) {
    return commit(run, authority, work, candidate, permit, databaseMillis, null);
  }

  void commitDataBatch(Row run, Snapshot authority, List<TimeExecution.Issued> issued, List<ExecutionFrame> frames,
      java.util.function.LongSupplier databaseMillis) {
    long through = frames.get(frames.size() - 1).round().input().position().laneSequence();
    var settlement = input.new DataBatchSettlement(run, through);
    for (int index = 0; index < frames.size(); index++) {
      var item = issued.get(index);
      commit(run, authority, item.work(), frames.get(index), item.permit(), databaseMillis, settlement);
    }
    settlement.requireComplete();
  }

  private Committed commit(Row run, Snapshot authority, TimeExecutionWork work, ExecutionFrame candidate,
      CommitPermit permit, java.util.function.LongSupplier databaseMillis, MyBatisTimeInput.DataBatchSettlement batch) {
    if (!work.round().equals(candidate.round())) throw conflict("TIME_EXECUTION_WORK_CHANGED");
    var binding = candidate.round().binding();
    var owner = requireAuthority(run, authority, binding);
    var stage = owner.stageId();
    var unit = owner.unitId();
    var head = head(run, owner);
    var duplicate = mapper.byTrigger(run.operationId(), stage, unit, candidate.round().triggerId().value());
    if (duplicate != null) {
      if (!duplicate.frame().equals(candidate)) throw conflict("TIME_EXECUTION_TRIGGER_CONFLICT");
      return new Committed(new Receipt(candidate.reference(), head.confirmedSeq() >= candidate.stateSeq()), false);
    }

    permit.require(work, databaseMillis.getAsLong());
    var history = history(run, head);
    var prior = last(history);
    if (!Objects.equals(candidate.round().predecessor(), prior == null ? null : prior.reference())
        || (prior != null && candidate.round().unitSequence() <= prior.round().unitSequence())) {
      throw conflict("TIME_EXECUTION_PREDECESSOR_STALE");
    }
    requireStageDeclarations(run, candidate);
    var transition = transition(run, authority, head, prior, candidate, work.inputProgress(), history.timers(), batch);
    var material = Material.of(run.operationId(), candidate, transition.outputDependency());
    long bytes = Math.addExact(head.materialBytes(), material.size());
    boolean continuous = continuous(run);
    if (candidate.stateSeq() - history.reclaimedSeq() > TimeExecution.MAX_UNIT_FRAMES
        || bytes > TimeExecution.MAX_UNIT_MATERIAL_BYTES) {
      throw conflict("TIME_EXECUTION_RECOVERY_LIMIT");
    }

    if (head.stateSeq() == 0) changed(mapper.insertHead(head));
    changed(mapper.insertFrame(material));
    if (continuous || staged(run)) {
      int produced = captureRows(run, candidate.reference(), candidate.outputs()).size();
      if (produced > 0 && mapper.incrementProduced(run.operationId(), produced) < 1) {
        throw conflict("TIME_EXECUTION_EFFECT_PROGRESS_WRITE_FAILED");
      }
    }
    var position = transition.settle();
    if (position != null) {
      if (batch != null) {
        batch.applyAfterFrameInsert();
      } else if (position.ahead()) {
        changed(mapper.retainTimePositionCompletion(new PositionCompletion(run.operationId(), position.channel(),
            position.lane(), position.position(), position.input().deliveryId().value(), stage, unit,
            candidate.stateSeq(), material.frameDigest())));
      } else {
        apply(position);
      }
    }
    var next = new Head(head.operationId(), stage, unit, owner.commitBranchId(), candidate.stateSeq(),
        head.confirmedSeq(), bytes, material.frameDigest(), head.confirmedDigest(), transition.pendingLane(),
        transition.pendingDelivery(), transition.completedDelivery());
    // 最终权威前沿写入仍检查同一许可，写状态或输入期间过期时回滚全部材料。
    int updated = mapper.advanceHead(head, next, permit.deadlineMillis());
    if (updated != 1) {
      permit.require(work, databaseMillis.getAsLong());
      changed(updated);
    }
    return new Committed(new Receipt(candidate.reference(), false), true);
  }

  Confirmed confirm(Row run, Snapshot authority, Binding binding, FrameRef requested,
      Supplier<List<Assignment>> readAssignments) {
    var head = head(run, requireAuthority(run, authority, binding));
    var durable = requireFrame(head, history(run, head), requested);
    boolean advanced = head.confirmedSeq() < durable.stateSeq();
    if (advanced) {
      changed(mapper.confirm(head, durable.stateSeq(), requested.digest().value()));
      if (staged(run)) publishStageExchange(run, durable, readAssignments);
    }
    return new Confirmed(new Receipt(requested, true), advanced);
  }

  /** 数据在原生产帧达到 R 后交接，水位线须等该阶段全部相关 Unit 的发布帧达到 R。 */
  private void publishStageExchange(Row run, ExecutionFrame frame, Supplier<List<Assignment>> readAssignments) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stage = frame.round().binding().stageId();
    var edge = MyBatisStageExchange.outgoing(plan, stage);
    var downstream = MyBatisStageExchange.stage(plan, edge.toStage());
    var evidence = frame.reference().digest().value();
    for (var emission : frame.outputs()) {
      if (emission.kind() != OutputKind.DATA) continue;
      if (edge.edge().from().portId().equals(emission.portId())) {
        if (downstream.role() == ExecutionPlan.Role.OPERATOR) {
          exchange().data(run, edge, evidence, emission.effectId().value(), emission.eventPayload(),
              SamplePlanAdmission.usesBoundedStageTime(plan));
        }
      } else {
        // 已由冻结阶段的端口契约核对为显式审计终点。保留原载荷与生产帧身份。
        exchange().terminal(new io.gewu.platform.control.domain.StageExchange.Terminal(run.operationId(), stage.value(),
            emission.effectId().value(), evidence, emission.eventPayload()));
      }
    }
    var kind = frame.round().kind();
    if (kind == Kind.PUBLISH_WATERMARK || kind == Kind.FINALIZE && SamplePlanAdmission.usesBoundedStageTime(plan)) {
      var cause = frame.round().control().causeId().value();
      if (!settled(run, cause)) return;

      // 阶段推进依赖 R 已覆盖全部相关 Unit。这里仍使用当前事务读取的归属，而非确认参数提供的单 Unit。
      var assignments = readAssignments.get();
      if (stageProgressConfirmed(run, assignments, stage.value(), cause)) {
        int acknowledged = Math.toIntExact(assignments.stream().filter(owner ->
            stage.value().equals(owner.stageId()) && Assignment.ARMED.equals(owner.state())).count());
        var control = frame.round().control();
        if (kind == Kind.FINALIZE) {
          propagateEnd(run, plan, stage, evidence, cause, control.analysisEnd(), control.targetTime(), acknowledged);
        } else {
          propagateWatermark(run, plan, stage, evidence, cause, control.targetTime(), acknowledged);
        }
      }
    }
  }

  private void propagateWatermark(Row run, ExecutionPlan plan, Identity stage, String evidence, String cause,
      TimestampValue target, int acknowledgedUnits) {
    // 确认所在事务固定发布证据，后到设备生成的 Unit 不参与已经关闭的历史批次。
    exchange().publish(run, stage, cause, evidence, target, acknowledgedUnits);
    var edge = MyBatisStageExchange.outgoing(plan, stage);
    if (MyBatisStageExchange.stage(plan, edge.toStage()).role() == ExecutionPlan.Role.OPERATOR) {
      exchange().watermark(run, edge, evidence, cause, target, SamplePlanAdmission.usesBoundedStageTime(plan));
    }
  }

  private void propagateEnd(Row run, ExecutionPlan plan, Identity stage, String evidence, String cause,
      TimestampValue analysisEnd, TimestampValue publication, int acknowledgedUnits) {
    // 当前事务内先接管各 Unit 的尾部 DATA，再交终结到下一阶段（含固定捕获目标）。
    exchange().end(run, stage, MyBatisStageExchange.outgoing(plan, stage), evidence, cause, analysisEnd, publication,
        acknowledgedUnits);
  }

  void requireNoActiveResponsibility(Row run) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    if (SamplePlanAdmission.usesBoundedStageTime(plan) && exchange().hasOutstanding(run)
        || plan.stages().stream().anyMatch(stage -> mapper.stageHeads(run.operationId(), stage.stageId().value()).stream()
            .anyMatch(head -> head.stateSeq() > 0))) {
      // 帧捕获和目标确认由后续输出适配器接续。当前不得自动释放这些材料。
      throw conflict("TIME_EXECUTION_RELEASE_PROOF_REQUIRED");
    }
  }

  /** 调试夹具停止接纳后只释放执行权和加载引用。已确认帧、捕获及水位线之后的定时器仍由原范围保管。 */
  void requireDebugPrefixSettled(Row run, Snapshot authority) {
    if (staged(run) && exchange().hasOutstanding(run)) throw conflict("DEBUG_EXCHANGE_SETTLEMENT_REQUIRED");
    for (var head : recoveryHeads(run, authority.assignments())) {
      var material = history(run, head);
      var current = last(material);
      if (head.stateSeq() != head.confirmedSeq() || current != null && !current.reference().equals(material.confirmed()))
        throw conflict("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED");
      var progress = current == null ? null : current.progress();
      if (head.pendingDeliveryId() != null || progress != null && (progress.pending() != null
          || progress.published() != null && firstDue(material.timers(),progress.published()) != null))
        throw conflict("DEBUG_TIME_PROGRESS_PENDING");
    }
    if (!pendingCaptures(run,authority).isEmpty()) throw conflict("TIME_EXECUTION_CAPTURE_PENDING");
  }

  void requireCompleted(Row run, Snapshot authority) {
    input.requireEnded(run);
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    if (SamplePlanAdmission.usesBoundedStageTime(plan)) {
      for (var stage : operatorStages(plan)) requireFinalized(run, authority, plan, stage, true);
      var sink = plan.stages().stream().filter(stage -> stage.role() == ExecutionPlan.Role.SINK).findFirst().orElseThrow();
      var incoming = MyBatisStageExchange.incoming(plan, sink.stageId());
      // 捕获核对完成后才结算目标 END。若绑定外部目标，控制面还要在本事务核对可交付责任。
      var marker = exchange().head(run, incoming);
      if (marker != null) {
        if (marker.terminal() == null) throw conflict("TIME_EXECUTION_FINALIZATION_PENDING");
        exchange().settle(marker);
      }
      return;
    }
    var route = SampleRound.Route.from(plan);
    requireFinalized(run, authority, plan, route.stage(), false);
  }

  private void requireFinalized(Row run, Snapshot authority, ExecutionPlan plan, StageSpec operator, boolean boundedStage) {
    var stage = operator.stageId().value();
    var end = boundedStage ? exchange().endPublication(run, MyBatisStageExchange.outgoing(plan, operator.stageId())) : null;
    if (boundedStage && (end == null || !stage.equals(end.stageId())
        || !Objects.equals(timestamp(end.analysisEndMillis()), input.analysisEnd(run)) || !settled(run, end.causeId()))) {
      throw conflict("TIME_EXECUTION_FINALIZATION_PENDING");
    }
    var units = new HashMap<String, Assignment>();
    authority.assignments().stream().filter(owner -> stage.equals(owner.stageId()))
        .forEach(owner -> units.put(owner.unitId(), owner));
    var heads = mapper.stageHeads(run.operationId(), stage);
    if (heads.size() != units.size() || end != null && end.acknowledgedUnits() != heads.size()) {
      throw conflict("TIME_EXECUTION_FINALIZATION_PENDING");
    }

    // 终结、恢复和交付各自有独立证据。只有全部完成才能撤销执行权并释放包引用。
    for (var head : heads) {
      var owner = units.get(head.unitId());
      if (owner == null || !owner.commitBranchId().equals(head.commitBranchId())) {
        throw conflict("TIME_EXECUTION_FINALIZATION_PENDING");
      }
      var history = history(run, head);
      var finalFrame = last(history);
      if (finalFrame == null || finalFrame.round().kind() != Kind.FINALIZE
          || finalFrame.progress() == null || !finalFrame.progress().finalized()
          || head.stateSeq() != head.confirmedSeq() || !finalFrame.reference().equals(history.confirmed())
          || head.completedDeliveryId() == null || !settled(run, head.completedDeliveryId())
          || end != null && (!end.causeId().equals(head.completedDeliveryId())
              || !Objects.equals(timestamp(end.publicationMillis()), finalFrame.progress().publicationTime()))) {
        throw conflict("TIME_EXECUTION_FINALIZATION_PENDING");
      }
      var expected = history.frames().stream()
          .flatMap(frame -> captureRows(run, frame.reference(), frame.outputs()).stream()).toList();
      var captured = mapper.capturedBefore(run.operationId(), stage, head.unitId(), head.stateSeq() + 1);
      if (!expected.equals(captured)) throw conflict("TIME_EXECUTION_CAPTURE_PENDING");
    }
  }

  Results results(Row run, int limit, SampleResultPolicy policy) {
    if (limit < 1 || limit > 256) throw new RunStartException("TIME_EXECUTION_RESULT_LIMIT", 400);
    long total = continuous(run) || staged(run) ? effectProgress(run).captured() : mapper.captureCount(run.operationId());
    var effects = mapper.runCaptures(run.operationId(), limit).stream().map(capture -> {
      var emission = WorkerPreparationCodec.read(capture.outputPayload().getBytes(StandardCharsets.UTF_8), Emission.class);
      if (emission.kind() != OutputKind.DATA || !emission.effectId().value().equals(capture.effectId())) {
        throw conflict("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH");
      }
      return new Result(capture.effectId(), capture.stageId(), capture.unitId(), capture.stateSeq(),
          policy.projectPayload(emission.eventPayload()));
    }).toList();
    return new Results(run.runId(), run.runScope(), run.runSpecFingerprint(), total, effects.size() < total, effects);
  }

  Receipt read(Row run, Snapshot authority, Binding binding, String trigger) {
    var head = head(run, requireAuthority(run, authority, binding));
    var stored = mapper.byTrigger(run.operationId(), head.stageId(), head.unitId(), trigger);
    if (stored == null) throw new RunStartException("TIME_EXECUTION_FRAME_NOT_FOUND", 404);
    var frame = requireFrame(head, history(run, head), stored.frame().reference());
    return new Receipt(frame.reference(), frame.stateSeq() <= head.confirmedSeq());
  }

  Recovery recover(Row run, Snapshot authority, Binding binding) {
    var history = history(run, head(run, requireAuthority(run, authority, binding)));
    return new Recovery(history.frames(), history.confirmed(), history.base());
  }

  List<Head> recoveryHeads(Row run, List<Assignment> assignments) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    return recoveryHeadsByStage(run, operatorStages(plan), assignments).values().stream().flatMap(List::stream).toList();
  }

  private record UnitBranch(String stageId, String unitId, String commitBranchId) {}

  private Map<String, List<Head>> recoveryHeadsByStage(Row run, List<StageSpec> stages, List<Assignment> assignments) {
    var branches = new HashSet<UnitBranch>();
    for (var owner : assignments) branches.add(new UnitBranch(owner.stageId(), owner.unitId(), owner.commitBranchId()));

    var byStage = new LinkedHashMap<String, List<Head>>();
    for (var stage : stages) {
      String stageId = stage.stageId().value();
      var heads = mapper.stageHeads(run.operationId(), stageId);
      for (var head : heads) {
        if (!branches.contains(new UnitBranch(head.stageId(), head.unitId(), head.commitBranchId()))) {
          throw conflict("TIME_EXECUTION_RECOVERY_AUTHORITY_MISMATCH");
        }
      }
      byStage.put(stageId, heads);
    }
    return byStage;
  }

  record RecoveryMaterial(List<TimeRecovery.Rehearsal> rehearsals, Map<String, ExecutionRound.Input> processed) {}

  RecoveryMaterial recoveryMaterial(Row run, List<Head> heads) {
    var cutoff = input.analysisEnd(run);
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var replay = new ArrayList<TimeRecovery.Rehearsal>();
    var processed = new HashMap<String, ExecutionRound.Input>();
    for (var head : heads) {
      boolean isIngress = !staged(plan) || MyBatisStageExchange.ingress(plan,
          MyBatisStageExchange.stage(plan, new Identity(head.stageId())));
      var history = history(run, head);
      for (var frame : history.frames()) {
        if (!isIngress || frame.round().kind() != Kind.DATA) continue;
        var record = frame.round().input();
        if (processed.putIfAbsent(record.deliveryId().value(), record) != null) {
          throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
        }
      }
      for (int index = Math.toIntExact(head.confirmedSeq() - history.baseSeq()); index < history.frames().size(); index++) {
        var frame = history.frames().get(index);
        var round = frame.round();
        if (round.input() != null) {
          if (isIngress) input.requireRecoveryInput(run, round.input());
          else exchange().requireReplay(run, round.input());
        }
        var previous = index == 0 ? (history.base() == null ? null : history.base().anchor().progress())
            : history.frames().get(index - 1).progress();
        var current = frame.progress();
        var pending = round.input() != null && current != null && current.pending() != null
            && !Objects.equals(previous, current) ? current.pending() : null;
        var terminal = round.kind() == Kind.INPUT_END && pending != null ? cutoff : null;
        var work = new TimeExecutionWork(round, VALUES.encodeTagged(businessKey(run, head.stageId(), head.unitId(), history)),
            history.frames().subList(0, index),
            pending, frame.inputProgress(), terminal, cutoff, history.base());
        replay.add(new TimeRecovery.Rehearsal(work, frame));
      }
    }
    return new RecoveryMaterial(List.copyOf(replay), Map.copyOf(processed));
  }

  void rebind(Row run, Head prior, Assignment replacement, String recoveryId) {
    if (prior == null) return;
    changed(mapper.insertBranch(new TimeRecovery.Branch(run.operationId(), prior.stageId(), prior.unitId(),
        replacement.commitBranchId(), prior.commitBranchId(), prior.stateSeq(), prior.frameDigest(),
        replacement.ownerEpoch(), recoveryId)));
    changed(mapper.rebindHead(prior, replacement.commitBranchId()));
  }

  List<Confirmation> pendingCaptures(Row run, Snapshot authority) {
    var result = new ArrayList<Confirmation>();
    for (var head : recoveryHeads(run, authority.assignments())) {
      var owner = authority.assignments().stream().filter(unit -> unit.unitId().equals(head.unitId())).findFirst().orElseThrow();
      var captured = new HashSet<String>();
      var current = history(run, head);
      mapper.capturedBetween(head, current.baseSeq(), head.stateSeq() + 1)
          .forEach(row -> captured.add(row.effectId()));
      for (var frame : current.frames()) {
        if (frame.stateSeq() <= head.confirmedSeq() && captureRows(run, frame.reference(), frame.outputs()).stream()
            .anyMatch(output -> !captured.contains(output.effectId()))) {
          result.add(new Confirmation(binding(run, owner), frame.reference()));
        }
      }
    }
    return List.copyOf(result);
  }

  List<Confirmation> pendingKafkaCaptures(Row run, Supplier<Snapshot> readAuthority) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    boolean continuous = SamplePlanAdmission.usesContinuousTime(plan);
    boolean staged = staged(plan);
    // 产出随帧提交，捕获和外部入队同事务。账目只判定待捕获，目标确认由交付队列推进。
    if (kafkaCapturesKnownEmpty(run)) return List.of();

    // 旧计划或缺少账目时仍从原帧恢复。存在待捕获输出时继续核对有效归属和 R。
    var authority = readAuthority.get();
    var heads = new HashMap<String, Head>();
    recoveryHeads(run, authority.assignments()).forEach(head -> heads.put(head.unitId(), head));
    if (heads.isEmpty()) return List.of();

    var owners = new HashMap<String, Assignment>();
    authority.assignments().forEach(owner -> owners.put(owner.unitId(), owner));
    var checkpoints = continuous ? checkpointMarks(run) : Map.<String, CheckpointMark>of();
    var result = new ArrayList<Confirmation>();

    // 只从能输出到结果端的阶段取候选。按帧页读取和批量核对捕获身份，免去逐 Unit 回放历史。
    for (var stage : operatorStages(plan)) {
      if (staged && MyBatisStageExchange.stage(plan, MyBatisStageExchange.outgoing(plan, stage.stageId()).toStage())
          .role() != ExecutionPlan.Role.SINK) continue;

      String stageId = stage.stageId().value();
      Material after = null;
      while (true) {
        var page = mapper.dataEmissionFrames(run.operationId(), stageId, after, CAPTURE_FRAME_PAGE_SIZE);
        var expected = new LinkedHashMap<FrameRef, List<CaptureKey>>();
        for (var material : page) {
          var head = heads.get(material.unitId());
          if (head == null || !stageId.equals(head.stageId())) throw conflict("TIME_EXECUTION_RECOVERY_AUTHORITY_MISMATCH");
          var checkpoint = checkpoints.get(material.unitId());
          if (material.stateSeq() > head.confirmedSeq()
              || checkpoint != null && material.stateSeq() <= checkpoint.baseSeq()) continue;

          var frame = material.frame();
          var keys = captureRows(run, frame.reference(), frame.outputs(), plan).stream().map(CaptureKey::of).toList();
          if (!keys.isEmpty()) expected.put(frame.reference(), keys);
        }
        if (!expected.isEmpty()) {
          var ids = expected.values().stream().flatMap(List::stream).map(CaptureKey::effectId).distinct().toList();
          var captured = new HashSet<>(mapper.capturedKeys(run.operationId(), stageId, ids));
          // 候选不会授予捕获权限。实际捕获仍从有效分支核对帧、前驱和水位线发布证明，再同事务入队。
          expected.forEach((frame, keys) -> {
            if (keys.stream().anyMatch(key -> !captured.contains(key))) {
              result.add(new Confirmation(binding(run, owners.get(frame.unitId().value())), frame));
            }
          });
        }
        if (page.size() < CAPTURE_FRAME_PAGE_SIZE) break;
        after = page.get(page.size() - 1);
      }
    }
    return List.copyOf(result);
  }

  record Captured(CaptureReceipt receipt, List<Capture> newRows) {}

  Captured capture(Row run, Snapshot authority, Confirmation request, int maxEffects) {
    var binding = request.binding();
    var frame = request.frame();
    var effects = outputs(run, authority, binding, frame);
    var planned = captureRows(run, frame, effects);
    var prior = mapper.captured(run.operationId(), binding.stageId().value(), binding.unitId().value(), frame.stateSeq());
    if (!prior.isEmpty()) {
      if (!prior.equals(planned)) throw conflict("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH");
      return new Captured(new CaptureReceipt(frame, prior.size()), List.of());
    }
    boolean continuous = continuous(run);
    if (!planned.isEmpty()) {
      var head = head(run, requireAuthority(run, authority, binding));
      if (continuous) {
        var released = mapper.captureRelease(head);
        if (released != null && frame.stateSeq() <= released.releasedThrough()) {
          requireCaptureRelease(released, mapper.checkpoint(run.operationId(), head.stageId(), head.unitId()));
          // outputs 已核验原帧与当前授权。返还原业务回执，早先释放的效果不重新占用捕获或目标责任。
          return new Captured(new CaptureReceipt(frame, planned.size()), List.of());
        }
      }
      var history = history(run, head);
      if (continuous && frame.stateSeq() <= history.baseSeq()) {
        throw conflict("TIME_EXECUTION_CAPTURE_EVIDENCE_MISMATCH");
      }
      var preceding = history.frames().stream().filter(previous -> previous.stateSeq() < frame.stateSeq())
          .flatMap(previous -> captureRows(run, previous.reference(), previous.outputs()).stream()).toList();
      if (!preceding.equals(mapper.capturedBetween(head, history.baseSeq(), frame.stateSeq()))) {
        throw conflict("TIME_EXECUTION_CAPTURE_PREDECESSOR_PENDING");
      }
    }
    if (!planned.isEmpty() && mapper.captureCount(run.operationId()) + planned.size() > maxEffects) {
      throw conflict("TIME_EXECUTION_CAPTURE_LIMIT");
    }
    // 平台捕获目标与控制库同事务，效果的唯一键保证重复调用不会再次交付。
    for (var capture : planned) changed(mapper.insertCapture(capture));
    if (!planned.isEmpty() && (continuous || staged(run))) changed(mapper.incrementCaptured(run.operationId(), planned.size()));
    return new Captured(new CaptureReceipt(frame, planned.size()), planned);
  }

  private static void requireCaptureRelease(CaptureRelease release, Checkpoint checkpoint) {
    if (checkpoint == null || release.releasedThrough() > checkpoint.baseSeq()
        || (release.releasedThrough() == checkpoint.baseSeq() && !release.checkpointDigest().equals(checkpoint.digest()))) {
      throw conflict("TIME_EXECUTION_CAPTURE_RELEASE_EVIDENCE_MISMATCH");
    }
  }

  private static List<Capture> captureRows(Row run, FrameRef frame, List<Emission> effects) {
    if (effects.isEmpty()) return List.of();

    return captureRows(run, frame, effects, ExecutionPlanCodec.read(run.spec().frozen()));
  }

  private static List<Capture> captureRows(Row run, FrameRef frame, List<Emission> effects, ExecutionPlan plan) {
    // 捕获目标只保存业务记录，时间标记的发布证据继续由阶段帧负责。
    Identity sinkPort = null;
    if (staged(plan)) {
      var edge = MyBatisStageExchange.outgoing(plan, frame.stageId());
      if (MyBatisStageExchange.stage(plan, edge.toStage()).role() != ExecutionPlan.Role.SINK) return List.of();
      sinkPort = edge.edge().from().portId();
    }
    var targetPort = sinkPort;
    return effects.stream().filter(output -> output.kind() == OutputKind.DATA)
        .filter(output -> targetPort == null || targetPort.equals(output.portId()))
        .map(output -> new Capture(run.operationId(), frame.stageId().value(), frame.unitId().value(),
            frame.stateSeq(), frame.digest().value(), output.effectId().value(), WorkerPreparationCodec.write(output)))
        .sorted(Comparator.comparing(Capture::effectId)).toList();
  }

  List<Emission> outputs(Row run, Snapshot authority, Binding binding, FrameRef requested) {
    var head = head(run, requireAuthority(run, authority, binding));
    var frame = requireFrame(head, history(run, head), requested);
    if (frame.stateSeq() > head.confirmedSeq()) throw conflict("TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED");
    if (frame.round().kind() == Kind.PUBLISH_WATERMARK || frame.round().kind() == Kind.FINALIZE) {
      String cause = frame.round().control().causeId().value();
      var plan = ExecutionPlanCodec.read(run.spec().frozen());
      boolean published;
      if (staged(plan) && frame.round().kind() == Kind.FINALIZE) {
        var end = exchange().endPublication(run, MyBatisStageExchange.outgoing(plan, new Identity(head.stageId())));
        published = end != null && end.causeId().equals(cause)
            && Objects.equals(timestamp(end.publicationMillis()), frame.round().control().targetTime());
      } else if (staged(plan)) {
        published = exchange().published(run, new Identity(head.stageId()), cause, frame.round().control().targetTime());
      } else {
        published = stageProgressConfirmed(run, authority.assignments(), head.stageId(), cause);
      }
      if (!settled(run, cause) || !published) {
        throw conflict("TIME_EXECUTION_PROGRESS_DEPENDENCY_PENDING");
      }
    }
    return frame.outputs();
  }

  private boolean stageProgressConfirmed(Row run, List<Assignment> assignments, String stage, String cause) {
    var publications = new HashMap<String, Material>();
    for (var material : mapper.publications(run.operationId(), stage, cause)) {
      material.frame();
      publications.put(material.unitId(), material);
    }
    var heads = new HashMap<String, Head>();
    for (var head : mapper.stageHeads(run.operationId(), stage)) heads.put(head.unitId(), head);
    return assignments.stream().filter(unit -> stage.equals(unit.stageId()) && Assignment.ARMED.equals(unit.state()))
        .allMatch(unit -> {
          var publication = publications.get(unit.unitId());
          var head = heads.get(unit.unitId());
          if (publication == null || head == null || !unit.commitBranchId().equals(head.commitBranchId())
              || head.confirmedSeq() < publication.stateSeq()) return false;
          requireFrame(head, history(run, head), publication.frame().reference());
          return true;
        });
  }

  private static Assignment requireAuthority(Row run, Snapshot authority, Binding binding) {
    if (run.phase() != Phase.PREPARED) {
      throw conflict("TIME_EXECUTION_GATE_OR_AUTHORITY_STALE");
    }
    return authority.requireArmedUnit(run, binding);
  }

  private Head head(Row run, Assignment owner) {
    return checkedHead(run, owner, mapper.head(run.operationId(), owner.stageId(), owner.unitId()));
  }

  private static Head checkedHead(Row run, Assignment owner, Head head) {
    if (head == null) {
      return new Head(run.operationId(), owner.stageId(), owner.unitId(), owner.commitBranchId(),
          0, 0, 0, null, null, null, null, null);
    }
    if (!head.commitBranchId().equals(owner.commitBranchId())) throw conflict("TIME_EXECUTION_BRANCH_REBIND_REQUIRED");
    return head;
  }

  private static void requireStageDeclarations(Row run, ExecutionFrame candidate) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    var stageId = candidate.round().binding().stageId();
    var stage = plan.stages().stream().filter(value -> value.stageId().equals(stageId)).findFirst()
        .orElseThrow(() -> conflict("TIME_EXECUTION_STAGE_UNKNOWN"));
    if (stage.role() != ExecutionPlan.Role.OPERATOR || (!staged(plan) && stage.nodeIds().size() != 1)
        || !stage.demands().time().profile().equals(candidate.round().binding().timeProfile())) {
      throw conflict("TIME_EXECUTION_STAGE_CONTRACT_MISMATCH");
    }
    var nodes = new HashMap<Identity, io.gewu.platform.sdk.ResolvedNode>();
    plan.nodes().stream().map(ExecutionPlan.NodeSpec::resolved).filter(node -> stage.nodeIds().contains(node.nodeId()))
        .forEach(node -> nodes.put(node.nodeId(), node));
    for (var change : candidate.stateChanges()) {
      var node = nodes.get(change.key().nodeId());
      if (node == null) throw conflict("TIME_EXECUTION_STATE_UNDECLARED");
      var descriptor = node.stateDescriptors().stream().filter(state -> state.nodeId().equals(change.key().nodeId())
          && state.stateName().equals(change.key().stateName().value())).findFirst()
          .orElseThrow(() -> conflict("TIME_EXECUTION_STATE_UNDECLARED"));
      if (descriptor.kind() != StateDescriptor.Kind.VALUE || !SampleState.CODEC_ID.equals(descriptor.codecId())
          || !descriptor.codecId().equals(change.codecId()) || !descriptor.stateFormatVersion().equals(change.format())
          || (descriptor.namespaceSchema() == null) != (change.key().namespace() == null)) {
        throw conflict("TIME_EXECUTION_STATE_CONTRACT_MISMATCH");
      }
      if (change.key().namespace() != null) {
        if (!node.requiredCapabilities().contains("NAMESPACED_VALUE_STATE_V1")) {
          throw conflict("TIME_EXECUTION_STATE_NAMESPACE_UNDECLARED");
        }
        requireEncoded(change.key().namespace(), descriptor.namespaceSchema(), 512);
      }
      if (change.value() != null) requireEncoded(change.value(), descriptor.valueSchema(),
          Math.min(16_384, descriptor.resourceLimit().maximumBytes()));
    }
    for (var change : candidate.timerChanges()) {
      var node = nodes.get(change.timer().nodeId());
      if (node == null || !node.requiredCapabilities().contains("EVENT_TIME_TIMER_V1")) {
        throw conflict("TIME_EXECUTION_TIMER_UNDECLARED");
      }
      if (change.timer().payload() != null) VALUES.decodeTagged(change.timer().payload());
    }
    for (var effect : candidate.outputs()) {
      var contract = staged(plan) ? stageOutputContract(plan, stage, nodes, effect.portId())
          : nodes.get(stage.nodeIds().get(0)).outputContracts().get(effect.portId().value());
      if (contract == null) throw conflict("TIME_EXECUTION_OUTPUT_PORT_UNKNOWN");
      if (effect.kind() == OutputKind.DATA) {
        if (staged(plan)) STAGE_EVENTS.requireContract(STAGE_EVENTS.decode(effect.eventPayload()), contract);
        else EVENTS.requireContract(EVENTS.decode(effect.eventPayload()), contract);
      }
    }
  }

  private static io.gewu.platform.contracts.EventContract stageOutputContract(ExecutionPlan plan, StageSpec stage,
      Map<Identity, io.gewu.platform.sdk.ResolvedNode> nodes, Identity port) {
    var normal = MyBatisStageExchange.outgoing(plan, stage.stageId()).edge();
    if (normal.from().portId().equals(port)) return normal.contract();
    return plan.terminals().stream().map(ExecutionPlan.TerminalSpec::output)
        .filter(endpoint -> nodes.containsKey(endpoint.nodeId()) && endpoint.portId().equals(port))
        .map(endpoint -> nodes.get(endpoint.nodeId()).outputContracts().get(port.value()))
        .findFirst().orElse(null);
  }

  private static void requireEncoded(String payload, io.gewu.platform.contracts.ValueType schema, long limit) {
    if (payload.getBytes(StandardCharsets.UTF_8).length > limit
        || !payload.equals(VALUES.encodeCanonical(VALUES.decode(payload, schema), schema))) {
      throw conflict("TIME_EXECUTION_STATE_PAYLOAD_INVALID");
    }
  }

  private Transition transition(Row run, Snapshot authority, Head head, ExecutionFrame prior,
      ExecutionFrame candidate, List<LaneProgress> issuedProgress, Map<TimerKey, TimerSlot> timers,
      MyBatisTimeInput.DataBatchSettlement batch) {
    var round = candidate.round();
    var previous = prior == null ? null : prior.progress();
    var next = candidate.progress();
    var pendingLane = head.pendingLaneId();
    var pendingDelivery = head.pendingDeliveryId();
    var completedDelivery = head.completedDeliveryId();
    String outputDependency = null;
    DeliveryProof settle = null;

    var cutoff = input.analysisEnd(run);
    applyTimers(timers, candidate, previous, cutoff);
    switch (round.kind()) {
      case DATA, WATERMARK, INPUT_IDLE, INPUT_RESUME, INPUT_END -> {
        if (pendingDelivery != null || (previous != null && previous.finalized())) {
          throw conflict("TIME_EXECUTION_WATERMARK_PENDING");
        }
        if (round.kind() != Kind.DATA) {
          requireStageCause(run, head.stageId(), round.input().deliveryId().value());
        }
        var proposed = round.kind() == Kind.DATA
            ? (batch == null ? dataProof(run, authority, head, round.input()) : new DeliveryProof(batch.next(round.input()), null))
            : proof(run, head.stageId(), round.input().position().laneId().value(), round.input().deliveryId().value());
        if (!proposed.input().equals(round.input())) throw conflict("TIME_EXECUTION_INPUT_MISMATCH");
        var target = proposed.target();
        var published = previous == null ? null : previous.published();
        if (round.kind() != Kind.DATA && target != null && (published == null || target.instant().isAfter(published.instant()))) {
          var firstStep = proposed.finalInput() ? WatermarkStep.TIMERS_PENDING : WatermarkStep.CALLBACK_PENDING;
          requireProgress(next, new Progress(published, target, firstStep, null, null, false));
          pendingLane = proposed.input().position().laneId().value();
          pendingDelivery = proposed.input().deliveryId().value();
        } else {
          requireProgress(next, previous);
          settle = proposed;
        }
      }
      case WATERMARK_CALLBACK -> {
        requirePending(previous, round.control().targetTime(), WatermarkStep.CALLBACK_PENDING);
        requireCause(pendingDelivery, round.control().causeId().value());
        requireProgress(next, new Progress(previous.published(), previous.pending(),
            WatermarkStep.TIMERS_PENDING, null, null, false));
      }
      case TIMER -> {
        if (pendingDelivery == null || previous == null) throw conflict("TIME_EXECUTION_TIMER_WITHOUT_WATERMARK");
        requirePending(previous, previous.pending(), WatermarkStep.TIMERS_PENDING);
        requireProgress(next, previous);
      }
      case PUBLISH_WATERMARK -> {
        requirePending(previous, round.control().targetTime(), WatermarkStep.TIMERS_PENDING);
        requireCause(pendingDelivery, round.control().causeId().value());
        if (firstDue(timers, TIME.timerBoundary(previous.pending(), cutoff)) != null) {
          throw conflict("TIME_EXECUTION_TIMERS_PENDING");
        }
        requireProgress(next, new Progress(previous.pending(), null, WatermarkStep.NONE, null, null, false));
        completedDelivery = pendingDelivery;
        outputDependency = pendingDelivery;
        if (allStageUnitsPublished(run, authority, head, completedDelivery)) {
          settle = proof(run, head.stageId(), pendingLane, pendingDelivery);
          if (!round.control().targetTime().equals(settle.target())) {
            throw conflict("TIME_EXECUTION_STAGE_WATERMARK_CHANGED");
          }
        }
        pendingLane = null;
        pendingDelivery = null;
      }
      case FINALIZE -> {
        requirePending(previous, round.control().targetTime(), WatermarkStep.TIMERS_PENDING);
        requireCause(pendingDelivery, round.control().causeId().value());
        var finalInput = proof(run, head.stageId(), pendingLane, pendingDelivery);
        var target = finalInput.target();
        if (!finalInput.finalInput() || !Objects.equals(cutoff, round.control().analysisEnd())
            || !target.equals(previous.pending()) || timers.values().stream().anyMatch(TimerSlot::active)) {
          throw conflict("TIME_EXECUTION_FINALIZATION_INVALID");
        }
        requireProgress(next, new Progress(previous.published(), null, WatermarkStep.NONE, cutoff, target, true));
        completedDelivery = pendingDelivery;
        outputDependency = pendingDelivery;
        if (allStageUnitsPublished(run, authority, head, completedDelivery)) settle = finalInput;
        pendingLane = null;
        pendingDelivery = null;
      }
    }
    if ((round.kind() == Kind.PUBLISH_WATERMARK
        && (candidate.outputs().size() != 1 || candidate.outputs().get(0).kind() != OutputKind.WATERMARK
            || !candidate.outputs().get(0).watermark().equals(round.control().targetTime())))
        || (round.kind() == Kind.FINALIZE && (candidate.outputs().isEmpty()
            || candidate.outputs().get(candidate.outputs().size() - 1).kind() != OutputKind.INPUT_END))
        || (round.kind() != Kind.PUBLISH_WATERMARK && round.kind() != Kind.FINALIZE
        && candidate.outputs().stream().anyMatch(effect -> effect.kind() != OutputKind.DATA))) {
      throw conflict("TIME_EXECUTION_OUTPUT_PROGRESS_INVALID");
    }
    if (round.kind() != Kind.DATA && round.kind() != Kind.TIMER && round.kind() != Kind.WATERMARK_CALLBACK
        && round.kind() != Kind.FINALIZE
        && (!candidate.stateChanges().isEmpty() || !candidate.timerChanges().isEmpty()
            || candidate.outputs().stream().anyMatch(effect -> effect.kind() == OutputKind.DATA))) {
      throw conflict("TIME_EXECUTION_CONTROL_WITH_BUSINESS_MUTATION");
    }
    if (!issuedProgress.equals(candidate.inputProgress()) || !stillSettleable(issuedProgress, settle)) {
      throw conflict("TIME_EXECUTION_INPUT_SETTLEMENT_MISMATCH");
    }
    return new Transition(pendingLane, pendingDelivery, completedDelivery, outputDependency, settle);
  }

  private static boolean stillSettleable(List<LaneProgress> issued, DeliveryProof settlement) {
    if (settlement == null) return issued.isEmpty();
    if (issued.size() != 1) return false;

    // 签出后的接管可继续推进 admitted。提交锁内仍须重算同一 Lane、依赖修订和结算位置。
    // 帧保存签出时的进度，权威游标使用本次事务查回的最新接管前沿。
    var requested = issued.get(0);
    var current = settlement.progress();
    return requested.laneId().equals(current.laneId())
        && requested.dependencies().equals(current.dependencies())
        && requested.settled() == current.settled()
        && requested.admitted() <= current.admitted();
  }

  private void requireStageCause(Row run, String stageId, String deliveryId) {
    var completed = new HashSet<String>();
    // 持有运行父锁。某些 Unit 已发布、其他 Unit 尚未开始时，阶段仍须保留同一推进原因。
    for (var head : mapper.stageHeads(run.operationId(), stageId)) {
      if (head.pendingDeliveryId() != null && !deliveryId.equals(head.pendingDeliveryId())) {
        throw conflict("TIME_EXECUTION_STAGE_WATERMARK_PENDING");
      }
      if (head.completedDeliveryId() != null && !deliveryId.equals(head.completedDeliveryId())) {
        completed.add(head.completedDeliveryId());
      }
    }
    for (var cause : completed) {
      if (!settled(run, cause)) throw conflict("TIME_EXECUTION_STAGE_WATERMARK_PENDING");
    }
  }

  private boolean allStageUnitsPublished(Row run, Snapshot authority, Head current, String completed) {
    var assignments = authority.assignments();
    // 持有运行父锁。签出优先处理排在前面的 Unit，先核对靠后的有效归属，通常可用一次主键查找确认阶段仍在等待。
    for (int index = assignments.size() - 1; index >= 0; index--) {
      var unit = assignments.get(index);
      if (!current.stageId().equals(unit.stageId()) || current.unitId().equals(unit.unitId())
          || !Assignment.ARMED.equals(unit.state())) {
        continue;
      }

      var other = mapper.head(run.operationId(), current.stageId(), unit.unitId());
      if (!publishedFor(unit, other, completed)) return false;

      // 一个 Unit 发布成功只证明自身进度。阶段结算前仍核对所有有效 Unit 的原因和提交分支。
      return allStageUnitsPublished(authority, current, completed, mapper.stageHeads(run.operationId(), current.stageId()));
    }
    return true;
  }

  private static boolean allStageUnitsPublished(Snapshot authority, Head current, String completed, List<Head> heads) {
    var published = new HashMap<String, Head>();
    for (var head : heads) published.put(head.unitId(), head);
    return authority.assignments().stream().filter(unit ->
        unit.stageId().equals(current.stageId()) && Assignment.ARMED.equals(unit.state())).allMatch(unit -> {
          if (unit.unitId().equals(current.unitId())) return true;
          return publishedFor(unit, published.get(unit.unitId()), completed);
        });
  }

  private static boolean publishedFor(Assignment unit, Head head, String cause) {
    return head != null && unit.commitBranchId().equals(head.commitBranchId())
        && cause.equals(head.completedDeliveryId());
  }

  private static List<LaneProgress> expectedLaneProgress(DeliveryProof proof) {
    return proof == null ? List.of() : List.of(proof.progress());
  }

  private History history(Row run, Head head) {
    return history(run, head, continuous(run), input.analysisEnd(run));
  }

  private History history(Row run, Head head, boolean continuous, TimestampValue cutoff) {
    var checkpoint = continuous ? mapper.checkpoint(run.operationId(), head.stageId(), head.unitId()) : null;
    var base = checkpoint == null ? null : readBase(run, head, checkpoint);
    long baseSeq = checkpoint == null ? 0 : checkpoint.baseSeq();
    long reclaimedSeq = checkpoint == null ? 0 : checkpoint.reclaimedSeq();
    var material = continuous ? mapper.framesAfter(head, baseSeq, TimeExecution.MAX_UNIT_FRAMES + 1)
        : mapper.orderedFrames(run.operationId(), head.stageId(), head.unitId());
    requireHistoryMaterial(head, baseSeq, reclaimedSeq, material.size());
    var frames = new ArrayList<ExecutionFrame>();
    var timers = new HashMap<TimerKey, TimerSlot>();
    var values = new HashMap<StateKey, StateChange>();
    if (base != null) {
      base.values().forEach(change -> values.put(change.key(), change));
      base.timers().forEach(cell -> timers.put(TimerKey.of(cell.timer()), new TimerSlot(cell.timer(), cell.active())));
    }
    FrameRef previous = base == null ? null : base.anchor().reference();
    FrameRef confirmed = head.confirmedSeq() == baseSeq ? previous : null;
    Progress progress = base == null ? null : base.anchor().progress();
    long bytes = checkpoint == null ? 0 : checkpoint.coveredBytes();
    boolean changedBranch = material.stream().anyMatch(row -> !head.commitBranchId().equals(row.commitBranchId()));
    var branches = checkpoint != null
        ? mapper.branchesFrom(run.operationId(), head.stageId(), head.unitId(), baseSeq, checkpoint.ownerEpoch())
        : changedBranch ? mapper.branches(run.operationId(), head.stageId(), head.unitId()) : List.<TimeRecovery.Branch>of();
    int link = 0;
    String branch = checkpoint != null ? checkpoint.branchId()
        : material.isEmpty() ? head.commitBranchId() : material.get(0).commitBranchId();
    long epoch = checkpoint == null ? 0 : checkpoint.ownerEpoch();
    for (var stored : material) {
      // 仅复用不可变帧的规范解码。每次从数据库读取的前缀、分支和恢复前沿仍逐条校验。
      var verified = verifiedFrames.verify(stored);
      var frame = verified.frame();
      while (link < branches.size() && branches.get(link).baseSeq() == baseSeq + frames.size()) {
        var recovered = branches.get(link++);
        branch = validateBranch(recovered, branch, previous, epoch);
        epoch = recovered.ownerEpoch();
      }
      if (previous == null) epoch = frame.round().binding().ownerEpoch();
      if (stored.stateSeq() != baseSeq + frames.size() + 1 || !branch.equals(stored.commitBranchId())
          || epoch != frame.round().binding().ownerEpoch()
          || !run.runScope().equals(frame.round().binding().runScope().value())
          || !run.runId().equals(frame.round().binding().runId().value())
          || !run.runSpecFingerprint().equals(frame.round().binding().runSpecFingerprint().value())
          || !Objects.equals(previous, frame.round().predecessor())) {
        throw conflict("TIME_EXECUTION_RECOVERY_PREFIX_MISMATCH");
      }
      applyTimers(timers, frame, progress, cutoff);
      if (continuous) for (var state : frame.stateChanges()) {
        if (state.value() == null) values.remove(state.key());
        else values.put(state.key(), state);
      }
      progress = frame.progress();
      previous = verified.reference();
      if (frame.stateSeq() == head.confirmedSeq()) confirmed = previous;
      frames.add(frame);
      bytes += verified.size();
    }
    while (link < branches.size() && branches.get(link).baseSeq() == baseSeq + frames.size()) {
      var recovered = branches.get(link++);
      branch = validateBranch(recovered, branch, previous, epoch);
      epoch = recovered.ownerEpoch();
    }
    if (link != branches.size()) throw conflict("TIME_EXECUTION_RECOVERY_HEAD_MISMATCH");
    requireHistoryHead(head, branch, bytes, previous, confirmed);
    return new History(List.copyOf(frames), confirmed, timers, base, values, checkpoint);
  }

  private static void requireHistoryMaterial(Head head, long baseSeq, long reclaimedSeq, int frames) {
    if (frames != head.stateSeq() - baseSeq || head.stateSeq() - reclaimedSeq > TimeExecution.MAX_UNIT_FRAMES
        || head.confirmedSeq() < baseSeq || head.materialBytes() > TimeExecution.MAX_UNIT_MATERIAL_BYTES) {
      throw conflict("TIME_EXECUTION_RECOVERY_MATERIAL_MISSING");
    }
  }

  private static void requireHistoryHead(Head head, String branch, long bytes, FrameRef latest, FrameRef confirmed) {
    if (!head.commitBranchId().equals(branch) || bytes != head.materialBytes()
        || !Objects.equals(head.frameDigest(), latest == null ? null : latest.digest().value())
        || !Objects.equals(head.confirmedDigest(), confirmed == null ? null : confirmed.digest().value())) {
      throw conflict("TIME_EXECUTION_RECOVERY_HEAD_MISMATCH");
    }
  }

  private static TimeReplayBase readBase(Row run, Head head, Checkpoint checkpoint) {
    if (!digest(checkpoint.payload()).equals(checkpoint.digest())) throw conflict("TIME_EXECUTION_CHECKPOINT_DIGEST_MISMATCH");
    var base = WorkerPreparationCodec.read(checkpoint.payload().getBytes(StandardCharsets.UTF_8), TimeReplayBase.class);
    var anchor = base.anchor();
    var binding = anchor.round().binding();
    if (anchor.stateSeq() != checkpoint.baseSeq() || anchor.stateSeq() > head.confirmedSeq()
        || !binding.stageId().value().equals(head.stageId()) || !binding.unitId().value().equals(head.unitId())
        || !binding.runId().value().equals(run.runId()) || !binding.runScope().value().equals(run.runScope())
        || !binding.runSpecFingerprint().value().equals(run.runSpecFingerprint())
        || binding.ownerEpoch() > checkpoint.ownerEpoch()) {
      throw conflict("TIME_EXECUTION_CHECKPOINT_BINDING_MISMATCH");
    }
    return base;
  }

  private static String digest(String payload) {
    return PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)).value();
  }

  static boolean continuous(Row run) {
    return run.planPayload() != null && SamplePlanAdmission.usesContinuousTime(ExecutionPlanCodec.read(run.spec().frozen()));
  }

  static boolean staged(Row run) {
    return run.planPayload() != null && staged(ExecutionPlanCodec.read(run.spec().frozen()));
  }

  private static boolean boundedStage(Row run) {
    return SamplePlanAdmission.usesBoundedStageTime(ExecutionPlanCodec.read(run.spec().frozen()));
  }

  private static boolean staged(ExecutionPlan plan) {
    return SamplePlanAdmission.usesStagedTime(plan);
  }

  private static String validateBranch(TimeRecovery.Branch edge, String prior, FrameRef base, long epoch) {
    if (base == null || !prior.equals(edge.priorBranchId()) || !base.digest().value().equals(edge.baseDigest())
        || edge.ownerEpoch() - 1 != epoch) {
      throw conflict("TIME_EXECUTION_RECOVERY_BRANCH_MISMATCH");
    }
    return edge.branchId();
  }

  private static void applyTimers(Map<TimerKey, TimerSlot> timers, ExecutionFrame frame, Progress previous, TimestampValue cutoff) {
    var trigger = frame.round().timer();
    if (trigger != null && (previous == null || previous.pending() == null
        || previous.step() != WatermarkStep.TIMERS_PENDING
        || !trigger.equals(firstDue(timers, TIME.timerBoundary(previous.pending(), cutoff))))) {
      throw conflict("TIME_EXECUTION_TIMER_CANDIDATE_STALE");
    }
    for (var change : frame.timerChanges()) {
      var timer = change.timer();
      var key = TimerKey.of(timer);
      var slot = timers.get(key);
      if (change.action() == TimerAction.REGISTER) {
        long next = slot == null ? 1 : Math.incrementExact(slot.timer().generation());
        if (timer.generation() != next || (slot == null && timers.size() >= 256)) {
          throw conflict("TIME_EXECUTION_TIMER_GENERATION_OR_LIMIT");
        }
        timers.put(key, new TimerSlot(timer, true));
      } else {
        if (slot == null || !slot.active() || !slot.timer().equals(timer)) {
          throw conflict("TIME_EXECUTION_TIMER_CANDIDATE_STALE");
        }
        timers.put(key, new TimerSlot(timer, false));
      }
    }
  }

  private static Timer firstDue(Map<TimerKey, TimerSlot> timers, TimestampValue watermark) {
    return timers.values().stream().filter(TimerSlot::active).map(TimerSlot::timer)
        .filter(timer -> !timer.dueTime().instant().isAfter(watermark.instant()))
        .min(Comparator.comparing((Timer timer) -> timer.dueTime().instant())
            .thenComparing(timer -> timer.nodeId().value()).thenComparing(timer -> timer.timerName().value()))
        .orElse(null);
  }

  private static TimestampValue timestamp(Long millis) {
    if (millis == null) return null;
    var time = Instant.ofEpochMilli(millis);
    return new TimestampValue(time.getEpochSecond(), time.getNano());
  }

  private static TimestampValue progressTarget(MyBatisTimeInput.Settlement settlement) {
    if (!settlement.finalInput()) return timestamp(settlement.nextWatermarkMillis());
    try {
      // 已接管信封的最大观察时间 L、最后阶段水位线 B 和分析终点 H 都来自同一持久运行。
      return TIME.finalPublication(timestamp(settlement.range().endMillis()),
          timestamp(settlement.binding().safeWatermarkMillis()), timestamp(settlement.maximumObservedMillis()));
    } catch (IllegalArgumentException overflow) {
      throw conflict("FINAL_PUBLICATION_TIME_OVERFLOW");
    }
  }

  private static void requirePending(Progress before, TimestampValue target, WatermarkStep step) {
    if (before == null || before.step() != step || !Objects.equals(before.pending(), target)) {
      throw conflict("TIME_EXECUTION_PROGRESS_STEP_INVALID");
    }
  }

  private static void requireCause(String pending, String proposed) {
    if (!proposed.equals(pending)) throw conflict("TIME_EXECUTION_PROGRESS_CAUSE_MISMATCH");
  }

  private static void requireProgress(Progress actual, Progress expected) {
    if (!Objects.equals(actual, expected)) throw conflict("TIME_EXECUTION_PROGRESS_TRANSITION_INVALID");
  }

  private ExecutionFrame requireFrame(Head head, History history, FrameRef requested) {
    if (requested.stateSeq() <= history.baseSeq()) {
      if (requested.stateSeq() <= history.reclaimedSeq()) {
        throw new RunStartException("TIME_EXECUTION_FRAME_COMPACTED", 410);
      }
      var stored = mapper.frameAt(head, requested.stateSeq());
      if (stored == null) throw conflict("TIME_EXECUTION_RECOVERY_MATERIAL_MISSING");
      var frame = stored.frame();
      if (!frame.reference().equals(requested)) throw conflict("TIME_EXECUTION_FRAME_REFERENCE_MISMATCH");
      return frame;
    }
    long index = requested.stateSeq() - history.baseSeq() - 1;
    if (index >= history.frames().size()) throw conflict("TIME_EXECUTION_FRAME_NOT_FOUND");
    var recorded = history.frames().get(Math.toIntExact(index));
    if (!recorded.reference().equals(requested)) throw conflict("TIME_EXECUTION_FRAME_REFERENCE_MISMATCH");
    return recorded;
  }

  private static void changed(int rows) {
    if (rows != 1) throw new IllegalStateException("TIME_EXECUTION_ATOMIC_WRITE_FAILED");
  }

  private static RunStartException conflict(String code) {
    return new RunStartException(code, 409);
  }
}
