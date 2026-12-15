package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.NodeRequirements;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 时间来源绑定。接纳位置、Lane 结算、水位线和已回收位置分别推进。 */
public final class InputProgress {
  public static final int MAX_PARTITIONS = 64;
  public static final int MAX_RECORDS_PER_LANE = 256;
  public static final int MAX_CONTINUOUS_RETAINED = 4096;
  public static final int MAX_CONTINUOUS_KEYS = 128;
  public static final int MAX_SEGMENT_PAGE = 64;
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();

  private InputProgress() {}

  public enum Mode { ACTIVE, IDLE, ENDED }

  public record Partition(String id, long sourceEpoch) {
    public Partition {
      new Identity(id);
      if (sourceEpoch < 1) throw new IllegalArgumentException("TIME_INPUT_SOURCE_EPOCH_INVALID");
    }
  }

  public record AnalysisRange(long startMillis, long endMillis) {
    public AnalysisRange {
      if (startMillis >= endMillis) throw new IllegalArgumentException("TIME_ANALYSIS_RANGE_INVALID");
    }
  }

  public record RegistrationRequest(Revision dependencies, List<Partition> partitions, AnalysisRange analysisRange,
      ContinuousPolicy continuous) {
    public RegistrationRequest(Revision dependencies, List<Partition> partitions) {
      this(dependencies, partitions, null, null);
    }

    public RegistrationRequest(Revision dependencies, List<Partition> partitions, AnalysisRange analysisRange) {
      this(dependencies, partitions, analysisRange, null);
    }

    public RegistrationRequest {
      Objects.requireNonNull(dependencies);
      partitions = List.copyOf(partitions);
      if (partitions.isEmpty() || partitions.size() > MAX_PARTITIONS
          || partitions.stream().map(Partition::id).distinct().count() != partitions.size()) {
        throw new IllegalArgumentException("TIME_INPUT_DEPENDENCIES_INVALID");
      }
      partitions = partitions.stream().sorted(Comparator.comparing(Partition::id)).toList();
      if (continuous != null && analysisRange != null) {
        throw new IllegalArgumentException("TIME_INPUT_CONTINUOUS_RANGE_UNEXPECTED");
      }
    }
  }

  /** 段内使用原始位置。额度限制同一个运行范围中全部来源分片的实际留存。 */
  public record ContinuousPolicy(int segmentSize, int maxRetainedPositions) {
    public ContinuousPolicy {
      if (segmentSize < 1 || segmentSize > MAX_RECORDS_PER_LANE || maxRetainedPositions < segmentSize
          || maxRetainedPositions > MAX_CONTINUOUS_RETAINED) {
        throw new IllegalArgumentException("TIME_INPUT_RETENTION_POLICY_INVALID");
      }
    }

    public long segmentOf(long position) {
      if (position < 1) throw new IllegalArgumentException("TIME_INPUT_POSITION_INVALID");
      return (position - 1) / segmentSize + 1;
    }

    public long firstPosition(long segment) {
      if (segment < 1 || segment > segmentOf(Long.MAX_VALUE)) {
        throw new IllegalArgumentException("TIME_INPUT_SEGMENT_INVALID");
      }
      return (segment - 1) * segmentSize + 1;
    }

    public long lastPosition(long segment) {
      long first = firstPosition(segment);
      return first + Math.min(segmentSize - 1L, Long.MAX_VALUE - first);
    }
  }

  public record PolicyRow(String operationId, int segmentSize, int maxRetainedPositions) {
    public ContinuousPolicy policy() {
      return new ContinuousPolicy(segmentSize, maxRetainedPositions);
    }
  }

  /** 回收前缀和接纳前缀独立持久化，以校验仍受保管的原字节连续性。 */
  public record RetentionLane(String operationId, String laneId, long releasedThrough,
      String releasedPrefix, String admittedPrefix) {
    public static RetentionLane initial(String operationId, String laneId) {
      var seed = PackageDigest.ofBytes(WorkerPreparationCodec.write(List.of("time-source-prefix-v1", operationId, laneId))
          .getBytes(StandardCharsets.UTF_8)).value();
      return new RetentionLane(operationId, laneId, 0, seed, seed);
    }
  }

  public static String advancePrefix(String previous, Material material) {
    new PackageDigest(previous);
    return PackageDigest.ofBytes(String.join("\n", "time-source-position-v1", previous,
        Long.toString(material.laneSequence()), material.digest()).getBytes(StandardCharsets.UTF_8)).value();
  }

  public record LaneRetention(String laneId, String sourcePartition, long admitted, long settled, long releasedThrough,
      long retained, long pending) {}

  public record RetentionView(ContinuousPolicy policy, long admitted, long settled, long retained, long pending,
      int admittedKeys, int maxKeys, boolean backpressured, List<LaneRetention> lanes) {
    public RetentionView {
      lanes = List.copyOf(lanes);
    }
  }

  public record RetainedPrefix(Map<String, RetentionLane> lanes, long retained) {}

  /** 来源接纳与运行观察都以已接纳位置、已回收前缀及原保管策略为依据。 */
  public static RetainedPrefix retainedPrefix(ContinuousPolicy policy, List<Cursor> cursors, List<RetentionLane> journals) {
    var byLane = new HashMap<String, RetentionLane>();
    for (var entry : journals) byLane.put(entry.laneId(), entry);
    if (cursors.isEmpty() || byLane.size() != cursors.size()) throw conflict("TIME_INPUT_RETENTION_STATE_MISSING");

    long retained = 0;
    for (var cursor : cursors) {
      var entry = byLane.get(cursor.laneId());
      if (entry == null || entry.releasedThrough() < 0 || entry.releasedThrough() > cursor.settled()
          || (entry.releasedThrough() > 0
              && entry.releasedThrough() != policy.lastPosition(policy.segmentOf(entry.releasedThrough())))) {
        throw conflict("TIME_INPUT_RETENTION_STATE_MISMATCH");
      }
      try {
        new PackageDigest(entry.releasedPrefix());
        new PackageDigest(entry.admittedPrefix());
        retained = Math.addExact(retained, cursor.admitted() - entry.releasedThrough());
      } catch (IllegalArgumentException | ArithmeticException corrupted) {
        throw conflict("TIME_INPUT_RETENTION_STATE_MISMATCH");
      }
    }
    if (retained > policy.maxRetainedPositions()) throw conflict("TIME_INPUT_RETENTION_STATE_MISMATCH");
    return new RetainedPrefix(Map.copyOf(byLane), retained);
  }

  public record Segment(long segment, long firstPosition, long lastPosition, long admittedThrough, long settledThrough) {}
  public record SegmentPage(String laneId, long releasedThrough, long admittedThrough,
      List<Segment> segments, Long nextAfterSegment) {
    public SegmentPage {
      segments = List.copyOf(segments);
    }
  }

  public record Replay(Request request, Receipt receipt) {}
  public record ReplayPage(String laneId, long segment, long releasedThrough,
      List<Replay> records, Long nextAfterPosition) {
    public ReplayPage {
      records = List.copyOf(records);
    }
  }

  public record RangeRow(String operationId, long startMillis, long endMillis) {}
  public record Discarded(String operationId, String deliveryId, String reason) {}
  public record DiscardCount(String reason, long count) {}

  public static boolean bounded(ExecutionPlan plan) {
    return SamplePlanAdmission.usesBoundedStageTime(plan)
        || plan.nodes().stream().filter(node -> node.role() == ExecutionPlan.Role.OPERATOR)
        .anyMatch(node -> node.resolved().requirements().time().boundedEndRequired());
  }

  /** 只有区间量表计能使用 H 处的采样作右侧证据。业务输出的分析范围仍是半开的。 */
  public static boolean outsideAnalysisRange(Identity profile, String recordKind, RangeRow range, long eventMillis) {
    if (range == null) return false;
    boolean rightBoundaryReading = NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1.equals(profile)
        && "meterReading".equals(recordKind);
    return eventMillis < range.startMillis() || eventMillis > range.endMillis()
        || eventMillis == range.endMillis() && !rightBoundaryReading;
  }

  public record Dependency(String sourcePartition, String laneId, long sourceEpoch) {
    public Dependency {
      new Partition(sourcePartition, sourceEpoch);
      new Identity(laneId);
    }

    public static Dependency of(String scope, String sourceNode, Partition partition) {
      var digest = PlanningFingerprint.of("time-input-lane-v1",
          List.of(new Identity(scope), new Identity(sourceNode), new Identity(partition.id())));
      return new Dependency(partition.id(), "lane-" + digest.value().substring(7), partition.sourceEpoch());
    }
  }

  public record Request(Revision dependencies, Input input) {
    public Request {
      Objects.requireNonNull(dependencies);
      Objects.requireNonNull(input);
    }
  }

  public record Binding(
      String operationId, String runScope, String runSpecFingerprint, String sourceNodeId,
      String sourceActor, String sourceService, String dependencyRevision, String dependencyDigest,
      Long safeWatermarkMillis) {
    public static Binding initial(RunStart.Row run, RunStart.Actor actor, String sourceNode,
        Revision revision, List<Dependency> dependencies) {
      var digest = InputProgress.dependencyDigest(revision, dependencies);
      return new Binding(run.operationId(), run.runScope(), run.runSpecFingerprint(), sourceNode, actor.actorId(),
          actor.serviceActor(), revision.value(), digest.value(), null);
    }

    public void requireSource(RunStart.Row run, RunStart.Actor actor) {
      if (!sourceActor.equals(actor.actorId()) || !sourceService.equals(actor.serviceActor())) {
        throw new RunStartException("TIME_INPUT_SOURCE_FORBIDDEN", 403);
      }
      if (!run.operationId().equals(operationId) || !run.runScope().equals(runScope)
          || !run.runSpecFingerprint().equals(runSpecFingerprint)) {
        throw conflict("TIME_INPUT_RUN_BINDING_MISMATCH");
      }
    }

    public void requireRevision(Revision revision) {
      if (!dependencyRevision.equals(revision.value())) throw conflict("TIME_INPUT_DEPENDENCIES_STALE");
    }
  }

  public record Cursor(
      String operationId, String laneId, String sourcePartition, long sourceEpoch,
      long admitted, long admittedSourcePosition, Long admittedWatermarkMillis, Mode admittedMode,
      long settled, long settledSourcePosition, Long settledWatermarkMillis, Mode settledMode) {
    public static Cursor initial(String operation, Dependency dependency) {
      return new Cursor(operation, dependency.laneId(), dependency.sourcePartition(), dependency.sourceEpoch(),
          0, 0, null, Mode.ACTIVE, 0, 0, null, Mode.ACTIVE);
    }

    public Dependency dependency() {
      return new Dependency(sourcePartition, laneId, sourceEpoch);
    }
  }

  /** 原始控制记录和业务载荷一起保管。摘要覆盖已绑定的依赖修订。 */
  public record Material(
      String operationId, String deliveryId, String laneId, long laneSequence,
      String eventId, String digest, String inputPayload) {
    public static Material of(String operationId, Request request) {
      String payload = WorkerPreparationCodec.write(request);
      String eventId = request.input().kind() == Kind.DATA
          ? EVENTS.decode(request.input().eventPayload()).eventId().value() : null;
      return new Material(operationId, request.input().deliveryId().value(), request.input().position().laneId().value(),
          request.input().position().laneSequence(), eventId, digest(payload), payload);
    }

    public Request request() {
      if (!digest.equals(digest(inputPayload))) throw conflict("TIME_INPUT_MATERIAL_DIGEST_MISMATCH");
      var request = WorkerPreparationCodec.read(inputPayload.getBytes(StandardCharsets.UTF_8), Request.class);
      if (!equals(of(operationId, request))) throw conflict("TIME_INPUT_MATERIAL_BINDING_MISMATCH");
      return request;
    }

    public Receipt receipt(Cursor cursor) {
      var request = request();
      return new Receipt(deliveryId, laneId, laneSequence, request.input().position().sourcePosition(),
          digest, laneSequence <= cursor.settled() ? "SETTLED" : "DURABLE_ACCEPTED");
    }

    private static String digest(String payload) {
      return PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)).value();
    }
  }

  public record Receipt(String deliveryId, String laneId, long laneSequence, long sourcePosition,
      String digest, String state) {}

  /** 完整变化的修订按运行和设备独立保存，首次接管绑定来源 Lane。 */
  public record SourceRevision(String operationId, String resultKey, String laneId, long revision) {
    public static SourceRevision of(Material material, RecordChange.Upsert change) {
      try {
        long number = Long.parseLong(change.revision().value());
        if (number >= 1) {
          return new SourceRevision(material.operationId(), change.resultKey().value(), material.laneId(), number);
        }
      } catch (NumberFormatException outOfRange) {
        // 与阶段交换保持相同的正 BIGINT 修订范围。
      }
      throw new RunStartException("TIME_INPUT_REVISION_INVALID", 400);
    }

    public void requireSuccessorOf(SourceRevision prior) {
      if (prior == null) {
        if (revision != 1) throw conflict("TIME_INPUT_REVISION_GAP");
        return;
      }
      if (!laneId.equals(prior.laneId)) throw conflict("TIME_INPUT_REVISION_LANE_MISMATCH");
      // 原投递的幂等查询先于此处。同一业务修订换投递身份不会占用一个新位置。
      if (revision <= prior.revision) throw conflict("TIME_INPUT_REVISION_CONFLICT");
      if (revision - prior.revision != 1) throw conflict("TIME_INPUT_REVISION_GAP");
    }
  }

  public record View(Binding binding, List<Cursor> lanes) {
    public View {
      lanes = List.copyOf(lanes);
    }

    public boolean ended() {
      return lanes.stream().allMatch(lane -> lane.settledMode() == Mode.ENDED);
    }
  }

  public record Source(String nodeId, EventContract contract, TextValue fixedDevice) {}

  public static boolean usesPointTime(ExecutionPlan plan) {
    return SamplePlanAdmission.usesStageExchangeTime(plan) || SamplePlanAdmission.usesBoundedStageTime(plan)
        || plan.nodes().stream().anyMatch(node ->
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(node.resolved().requirements().time().profile()));
  }

  /** 时间接入仍绑定平台已冻结的计划。第一阶段仅支持一个真实来源出口。 */
  public static Source source(ExecutionPlan plan) {
    var sources = plan.nodes().stream().filter(node -> node.role() == ExecutionPlan.Role.SOURCE).toList();
    boolean boundedStages = SamplePlanAdmission.usesBoundedStageTime(plan);
    boolean staged = SamplePlanAdmission.usesStageExchangeTime(plan) || boundedStages;
    if (sources.size() != 1 || (!staged && plan.nodes().stream().anyMatch(node ->
        !NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(node.resolved().requirements().time().profile())))) {
      throw conflict("TIME_INPUT_POINT_PLAN_REQUIRED");
    }
    var source = sources.get(0).resolved();
    var contracts = source.outputContracts();
    var profile = boundedStages ? TimeProfile.require(source.requirements().time().profile()) : TimeProfile.POINT_EVENT_TIME_MS_V1;
    if (contracts.size() != 1 || !profile.accepts(contracts.values().iterator().next())) {
      throw conflict("TIME_INPUT_SOURCE_CONTRACT_UNSUPPORTED");
    }
    TextValue fixedDevice = null;
    if (profile == TimeProfile.MODE_COVERAGE_EVENT_TIME_MS_V1) {
      var configured = source.canonicalConfig().value().values().get("deviceId");
      if (!(configured instanceof TextValue device)) throw conflict("TIME_INPUT_MODE_DEVICE_REQUIRED");
      fixedDevice = new TextValue(new Identity(device.value()).value());
    }
    return new Source(source.nodeId().value(), contracts.values().iterator().next(), fixedDevice);
  }

  public static EventRecord requireDataContract(Request request, EventContract contract) {
    try {
      var event = EVENTS.decode(request.input().eventPayload());
      EVENTS.requireContract(event, contract);
      if (event.change() instanceof RecordChange.Upsert
          && !event.eventTime().equals(event.payload().values().get("effectiveTime"))) {
        throw new IllegalArgumentException("source effectiveTime must equal eventTime");
      }
      return event;
    } catch (IllegalArgumentException invalid) {
      throw new RunStartException("TIME_INPUT_DATA_CONTRACT_INVALID", 400);
    }
  }

  public static Cursor admit(Cursor cursor, Request request) {
    return admit(cursor, request, null);
  }

  public static Cursor admit(Cursor cursor, Request request, ContinuousPolicy continuous) {
    var position = request.input().position();
    requireLane(cursor, request);
    if (position.laneSequence() != cursor.admitted() + 1
        || position.sourcePosition() != cursor.admittedSourcePosition() + 1) {
      throw conflict("TIME_INPUT_LANE_GAP");
    }
    if (continuous == null && position.laneSequence() > MAX_RECORDS_PER_LANE) {
      throw conflict("TIME_INPUT_FINITE_LANE_LIMIT");
    }
    if (continuous != null && request.input().kind() == Kind.INPUT_END) throw conflict("TIME_INPUT_CONTINUOUS_END_UNSUPPORTED");
    var next = advance(cursor.admittedMode(), cursor.admittedWatermarkMillis(), request.input());
    return new Cursor(cursor.operationId(), cursor.laneId(), cursor.sourcePartition(), cursor.sourceEpoch(),
        position.laneSequence(), position.sourcePosition(), next.watermark(), next.mode(),
        cursor.settled(), cursor.settledSourcePosition(), cursor.settledWatermarkMillis(), cursor.settledMode());
  }

  public static Cursor settle(Cursor cursor, Request request) {
    var position = request.input().position();
    requireLane(cursor, request);
    if (position.laneSequence() != cursor.settled() + 1 || position.laneSequence() > cursor.admitted()
        || position.sourcePosition() != cursor.settledSourcePosition() + 1) {
      throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");
    }
    var next = advance(cursor.settledMode(), cursor.settledWatermarkMillis(), request.input());
    return new Cursor(cursor.operationId(), cursor.laneId(), cursor.sourcePartition(), cursor.sourceEpoch(),
        cursor.admitted(), cursor.admittedSourcePosition(), cursor.admittedWatermarkMillis(), cursor.admittedMode(),
        position.laneSequence(), position.sourcePosition(), next.watermark(), next.mode());
  }

  public static void requireLane(Cursor cursor, Request request) {
    var position = request.input().position();
    if (cursor.sourceEpoch() != position.sourceEpoch() || !cursor.laneId().equals(position.laneId().value())
        || !cursor.sourcePartition().equals(position.sourcePartition().value())) {
      throw conflict("TIME_INPUT_SOURCE_FENCED");
    }
  }

  private record LaneTime(Mode mode, Long watermark) {}

  private static LaneTime advance(Mode mode, Long watermark, Input input) {
    return switch (input.kind()) {
      case DATA, WATERMARK -> {
        if (mode != Mode.ACTIVE) throw conflict("TIME_INPUT_CONTROL_ORDER_INVALID");
        if (input.kind() == Kind.DATA) yield new LaneTime(mode, watermark);
        long value;
        try {
          value = input.watermark().instant().toEpochMilli();
        } catch (ArithmeticException outOfRange) {
          throw conflict("TIME_INPUT_WATERMARK_RANGE_INVALID");
        }
        if (watermark != null && value < watermark) throw conflict("TIME_INPUT_WATERMARK_REGRESSION");
        yield new LaneTime(mode, value);
      }
      case INPUT_IDLE -> {
        if (mode != Mode.ACTIVE) throw conflict("TIME_INPUT_CONTROL_ORDER_INVALID");
        yield new LaneTime(Mode.IDLE, watermark);
      }
      case INPUT_RESUME -> {
        if (mode != Mode.IDLE) throw conflict("TIME_INPUT_CONTROL_ORDER_INVALID");
        yield new LaneTime(Mode.ACTIVE, watermark);
      }
      case INPUT_END -> {
        if (mode == Mode.ENDED) throw conflict("TIME_INPUT_CONTROL_ORDER_INVALID");
        yield new LaneTime(Mode.ENDED, watermark);
      }
      default -> throw conflict("TIME_INPUT_KIND_INVALID");
    };
  }

  /** 未确认分片不参与虚假推进；全空闲和恢复都保留已取得的有限前沿。 */
  public static Long safeWatermark(Long previous, List<Cursor> lanes) {
    Long minimum = null;
    for (var lane : lanes) {
      if (lane.settledMode() != Mode.ACTIVE) continue;
      Long watermark = lane.settledWatermarkMillis();
      if (watermark == null) return previous;
      if (minimum == null || watermark < minimum) minimum = watermark;
    }
    return minimum == null || (previous != null && minimum < previous) ? previous : minimum;
  }

  public static void requireDependencies(Binding binding, List<Cursor> lanes) {
    var dependencies = lanes.stream().map(Cursor::dependency)
        .sorted(Comparator.comparing(Dependency::sourcePartition)).toList();
    var partitions = new HashSet<String>();
    if (dependencies.isEmpty() || dependencies.size() > MAX_PARTITIONS
        || dependencies.stream().anyMatch(dep -> !partitions.add(dep.sourcePartition()))) {
      throw conflict("TIME_INPUT_DEPENDENCY_MATERIAL_MISSING");
    }
    if (!dependencyDigest(new Revision(binding.dependencyRevision()), dependencies).value()
        .equals(binding.dependencyDigest())) {
      throw conflict("TIME_INPUT_DEPENDENCY_MATERIAL_MISMATCH");
    }
  }

  private static PackageDigest dependencyDigest(Revision revision, List<Dependency> dependencies) {
    // 指纹输入只含公共身份和数字，持久化 DTO 不进入 SDK 编码闭集。
    var identity = dependencies.stream()
        .map(dep -> List.of(new Identity(dep.sourcePartition()), new Identity(dep.laneId()), dep.sourceEpoch()))
        .toList();
    return PlanningFingerprint.of("time-input-dependencies-v1", List.of(revision, identity));
  }

  private static RunStartException conflict(String code) {
    return new RunStartException(code, 409);
  }
}
