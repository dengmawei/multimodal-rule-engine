package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.EventContract.ChangeMode;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.InputProgress.*;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.json.EventRecordJsonCodec;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 时间入箱共享运行行父锁。业务材料与接纳游标同事务，读取原责任不重新接纳。 */
final class MyBatisTimeInput {
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private static final int RECOVERY_PAGE_SIZE = 32;
  private static final int MATERIAL_INSERT_BATCH_BYTE_BUDGET = 128 * 1024;
  private final TimeInputMapper mapper;

  MyBatisTimeInput(TimeInputMapper mapper) {
    this.mapper = Objects.requireNonNull(mapper);
  }

  boolean bindingAbsent(Row run) {
    return mapper.binding(run.operationId()) == null;
  }

  View register(Row run, Actor actor, RegistrationRequest request) {
    var plan = ExecutionPlanCodec.read(run.spec().frozen());
    Source source = InputProgress.source(plan);
    var range = request.analysisRange();
    var continuous = request.continuous();
    if (protectsContinuousSource(plan) != (continuous != null)) {
      throw conflict("TIME_INPUT_CONTINUOUS_POLICY_REQUIRED_OR_UNEXPECTED");
    }
    if (InputProgress.bounded(plan) != (range != null)) throw conflict("TIME_ANALYSIS_RANGE_REQUIRED_OR_UNEXPECTED");
    if (SamplePlanAdmission.usesBoundedStageTime(plan)) requireFrozenRange(plan, range);
    var dependencies = request.partitions().stream()
        .map(partition -> Dependency.of(run.runScope(), source.nodeId(), partition)).toList();
    var candidate = Binding.initial(run, actor, source.nodeId(), request.dependencies(), dependencies);
    var existing = mapper.binding(run.operationId());
    if (existing != null) {
      existing.requireSource(run, actor);
      existing.requireRevision(request.dependencies());
      if (!existing.dependencyDigest().equals(candidate.dependencyDigest())) {
        throw conflict("TIME_INPUT_DEPENDENCIES_ALREADY_FIXED");
      }
      if (range != null && !new RangeRow(run.operationId(), range.startMillis(), range.endMillis())
          .equals(mapper.analysisRange(run.operationId()))) throw conflict("TIME_ANALYSIS_RANGE_ALREADY_FIXED");
      if (continuous != null && !continuous.equals(requirePolicy(run.operationId()))) {
        throw conflict("TIME_INPUT_RETENTION_POLICY_ALREADY_FIXED");
      }
      return view(existing);
    }

    changed(mapper.insertBinding(candidate));
    if (range != null) changed(mapper.insertAnalysisRange(new RangeRow(run.operationId(), range.startMillis(), range.endMillis())));
    if (continuous != null) {
      changed(mapper.insertContinuousPolicy(new PolicyRow(run.operationId(), continuous.segmentSize(),
          continuous.maxRetainedPositions())));
    }
    for (var dependency : dependencies) {
      changed(mapper.insertLane(Cursor.initial(run.operationId(), dependency)));
      if (continuous != null) {
        changed(mapper.insertRetentionLane(RetentionLane.initial(run.operationId(), dependency.laneId())));
      }
    }
    return view(candidate);
  }

  private static void requireFrozenRange(ExecutionPlan plan, AnalysisRange range) {
    var frozen = BoundedStagePlan.range(plan);
    // 数据读取范围已随节点冻结，入口登记不能截去右侧表计证据或改变统计起止。
    if (range.startMillis() != frozen.startMillis() || range.endMillis() != frozen.endMillis()) {
      throw conflict("TIME_ANALYSIS_RANGE_PLAN_MISMATCH");
    }
  }

  View read(Row run, Actor actor) {
    return view(sourceBinding(run, actor));
  }

  Binding sourceBinding(Row run, Actor actor) {
    var binding = requireBinding(run);
    binding.requireSource(run, actor);
    return binding;
  }

  record Admitted(Receipt receipt, boolean created) {}

  void fixKafkaKeyLimit(Row run, int limit, boolean firstRegistration) {
    if (!firstRegistration) {
      if (kafkaKeyLimit(run.operationId()) != limit) {
        throw conflict("TIME_INPUT_SOURCE_KEY_LIMIT_ALREADY_FIXED");
      }
    } else if (limit != InputProgress.MAX_CONTINUOUS_KEYS) {
      changed(mapper.insertKafkaSourceKeyLimit(run.operationId(), limit));
    }
  }

  private int kafkaKeyLimit(String operation) {
    Integer stored = mapper.kafkaSourceKeyLimit(operation);
    return stored == null ? InputProgress.MAX_CONTINUOUS_KEYS : stored;
  }

  /** 只在持有同一运行父锁的一次接纳事务中复用，不把未提交键数缓存到后续重试。 */
  private final class SourceKeyBudget {
    private final String operation;
    private final boolean kafka;
    private final Set<String> known = new HashSet<>();
    private final List<String> newKeys = new ArrayList<>();
    private Set<String> probed = Set.of();
    private Integer remaining;

    SourceKeyBudget(String operation, boolean kafka) {
      this.operation = operation;
      this.kafka = kafka;
    }

    void reserve(String key, boolean deferInsert) {
      if (known.contains(key)) return;
      if (!probed.contains(key) && mapper.knownSourceKey(operation, key)) {
        known.add(key);
        return;
      }

      if (remaining == null) {
        int limit = kafka ? kafkaKeyLimit(operation) : InputProgress.MAX_CONTINUOUS_KEYS;
        remaining = limit - mapper.sourceKeyCount(operation);
      }
      if (remaining <= 0) throw new RunStartException("TIME_INPUT_SOURCE_KEY_QUOTA", 429);

      if (deferInsert) newKeys.add(key);
      else changed(mapper.insertSourceKey(operation, key));
      known.add(key);
      remaining--;
    }

    void flush() {
      if (!newKeys.isEmpty()) changed(mapper.insertSourceKeys(operation, newKeys), newKeys.size());
    }

    void prefetch(Set<String> keys) {
      if (keys.isEmpty()) return;
      probed = keys;
      known.addAll(mapper.knownSourceKeys(operation, List.copyOf(keys)));
    }
  }

  Admitted accept(Row run, Actor actor, Request request) {
    var binding = sourceBinding(run, actor);
    var admission = new Admission(run, binding, request.input().position().laneId().value(), false);
    var result = admission.accept(request);
    if (result.created()) admission.persistPosition();
    return result;
  }

  /** 一个 Kafka 分区批次只在持有运行父锁的接纳事务内使用该视图。回滚或重试后重新读取。 */
  final class Admission {
    private final Row run;
    private final Binding binding;
    private final String laneId;
    private final SourceKeyBudget keys;
    private Cursor originalCursor;
    private Cursor cursor;
    private ExecutionPlan plan;
    private Source source;
    private String keyDomain;
    private KafkaIdentityProbe probe;
    private ContinuousPolicy continuous;
    private RetentionLane journal;
    private String admittedPrefix;
    private final List<TimeInputMapper.SourceSegmentSeal> segmentSeals = new ArrayList<>();
    private final List<Material> pendingMaterials = new ArrayList<>();
    private boolean bounded;
    private boolean batchWrites;
    private long retained;

    Admission(Row run, Binding binding, String laneId, boolean kafka) {
      this.run = run;
      this.binding = binding;
      this.laneId = laneId;
      this.keys = new SourceKeyBudget(run.operationId(), kafka);
    }

    Admitted accept(Request request) {
      return MyBatisTimeInput.this.accept(this, request);
    }

    void prefetchKafkaIdentities(KafkaIngress.Partition partition, long nextOffset,
        List<KafkaIngress.PolledRecord> records) {
      if (records.size() < 2) return;

      var deliveries = new HashSet<String>();
      var events = new HashSet<String>();
      var devices = new HashSet<PublicValue>();
      for (var record : records) {
        if (record.offset() < nextOffset || record.offset() == Long.MAX_VALUE) continue;
        deliveries.add(partition.deliveryId(record.offset()).value());

        if (record.body().kind() != Kind.DATA || record.body().eventPayload() == null) continue;
        try {
          var event = EVENTS.decode(record.body().eventPayload());
          events.add(event.eventId().value());
          devices.add(event.entityKey());
        } catch (IllegalArgumentException invalidEvent) {
          // 预读只收集已识别的身份。正式接纳仍在原位置验证信封并决定首个失败。
        }
      }
      if (deliveries.size() < 2) return;

      var materials = new HashMap<String, Material>();
      for (var material : mapper.materialsByDelivery(run.operationId(), List.copyOf(deliveries))) {
        materials.put(material.deliveryId(), material);
      }
      var boundEvents = new HashSet<String>();
      if (!events.isEmpty()) boundEvents.addAll(mapper.boundEventIds(run.operationId(), List.copyOf(events)));
      probe = new KafkaIdentityProbe(deliveries, events, devices, materials, boundEvents);
    }

    private Material previousDelivery(Material incoming) {
      var deliveryId = incoming.deliveryId();
      if (probe != null && probe.deliveries().contains(deliveryId)) return probe.materials().get(deliveryId);
      return mapper.material(run.operationId(), deliveryId);
    }

    private boolean eventAlreadyBound(String eventId) {
      if (probe != null && probe.events().contains(eventId)) return probe.boundEvents().contains(eventId);
      return mapper.materialForEvent(run.operationId(), eventId) != null;
    }

    private Source eventSource() {
      if (source == null) source = InputProgress.source(plan);
      return source;
    }

    private void reserveDevice(PublicValue device) {
      if (keyDomain == null) {
        var stage = SamplePlanAdmission.usesStageExchangeTime(plan) ? MyBatisStageExchange.operatorStages(plan).get(0)
            : SampleRound.Route.from(plan).stage();
        keyDomain = stage.demands().partition().keyDomain().value();
        if (probe != null) {
          var digests = new HashSet<String>();
          for (var candidate : probe.devices()) {
            try {
              digests.add(SampleState.key(keyDomain, candidate));
            } catch (IllegalArgumentException invalidKey) {
              // 该键在走到它自己的保管额度校验时按原规则拒绝。
            }
          }
          keys.prefetch(digests);
        }
      }

      final String key;
      try {
        key = SampleState.key(keyDomain, device);
      } catch (IllegalArgumentException invalidKey) {
        throw invalid("TIME_INPUT_DEVICE_KEY_INVALID");
      }
      keys.reserve(key, batchWrites);
    }

    private void storeMaterial(Material material) {
      if (batchWrites) pendingMaterials.add(material);
      else changed(mapper.insertMaterial(material));

      if (probe != null) {
        probe.materials().put(material.deliveryId(), material);
        if (material.eventId() != null) probe.boundEvents().add(material.eventId());
      }
    }

    private void flushMaterials() {
      int start = 0;
      long estimatedBytes = 0;
      for (int i = 0; i < pendingMaterials.size(); i++) {
        // 为 UTF-8 编码、SQL 转义和固定列留出空间。较大信封沿用原单条 SQL。
        long nextBytes = 6L * pendingMaterials.get(i).inputPayload().length() + 4096;
        if (i > start && estimatedBytes + nextBytes > MATERIAL_INSERT_BATCH_BYTE_BUDGET) {
          insertMaterials(start, i);
          start = i;
          estimatedBytes = 0;
        }
        estimatedBytes += nextBytes;
      }
      if (start < pendingMaterials.size()) insertMaterials(start, pendingMaterials.size());
    }

    private void insertMaterials(int from, int to) {
      if (to - from == 1) changed(mapper.insertMaterial(pendingMaterials.get(from)));
      else changed(mapper.insertMaterials(pendingMaterials.subList(from, to)), to - from);
    }

    void persistPosition() {
      // 顺序验收后再落库。批内暂存的信封和键须在接管游标、摘要和 Kafka 位点推进前持久化。
      keys.flush();
      flushMaterials();
      changed(mapper.advanceAdmission(originalCursor, cursor));
      if (journal != null) {
        changed(mapper.advanceAdmittedPrefix(journal, admittedPrefix));
        // 段末摘要与原信封、接管前沿一同提交。回收只能用它验证已具备恢复依据的前缀。
        if (!segmentSeals.isEmpty() && mapper.insertSourceSegmentSeals(segmentSeals) != segmentSeals.size()) {
          throw conflict("TIME_RECOVERY_INPUT_PREFIX_MISMATCH");
        }
      }
    }

    private void readPosition() {
      if (cursor != null) return;

      originalCursor = requireLane(run.operationId(), laneId);
      cursor = originalCursor;
      plan = ExecutionPlanCodec.read(run.spec().frozen());
      bounded = InputProgress.bounded(plan);
      if (protectsContinuousSource(plan)) {
        continuous = requirePolicy(run.operationId());
        var retention = retentionState(binding, continuous);
        journal = retention.lanes().get(laneId);
        if (journal != null) admittedPrefix = journal.admittedPrefix();
        retained = retention.retained();
      }
      // 仅追加的持续来源使用批写，保留修订和有界来源原有逐条事务路径。
      batchWrites = probe != null && journal != null && !bounded
          && eventSource().contract().changeSemantics().modes().equals(Set.of(ChangeMode.APPEND));
    }
  }

  /** 集合同时保存批内新增的事实。单表预读未覆盖的身份仍走原逐条核对。 */
  private record KafkaIdentityProbe(Set<String> deliveries, Set<String> events, Set<PublicValue> devices,
      Map<String, Material> materials, Set<String> boundEvents) {}

  private Admitted accept(Admission admission, Request request) {
    var run = admission.run;
    var binding = admission.binding;
    binding.requireRevision(request.dependencies());
    var incoming = Material.of(run.operationId(), request);
    var prior = knownReceipt(incoming, admission.previousDelivery(incoming));
    if (prior != null) return new Admitted(prior, false);

    admission.readPosition();
    var before = admission.cursor;
    var plan = admission.plan;
    var continuous = admission.continuous;
    var laneRetention = admission.journal;
    if (laneRetention != null) requireAvailablePosition(before, request, laneRetention);
    var after = InputProgress.admit(before, request, continuous);
    SourceRevision sourceRevision = null;
    SourceRevision previousSourceRevision = null;
    EventRecord event = null;
    if (request.input().kind() == Kind.DATA) {
      var source = admission.eventSource();
      event = InputProgress.requireDataContract(request, source.contract());
      if (source.fixedDevice() != null && !source.fixedDevice().equals(event.entityKey())) {
        throw new RunStartException("TIME_INPUT_DEVICE_OUTSIDE_FROZEN_SCOPE", 400);
      }
      // 同一采样换了投递位置仍违反来源身份契约，避免重放时把它当新样本计算。
      if (admission.eventAlreadyBound(incoming.eventId())) {
        throw conflict("TIME_INPUT_EVENT_ID_ALREADY_BOUND");
      }
      if (event.change() instanceof RecordChange.Upsert change) {
        sourceRevision = SourceRevision.of(incoming, change);
        previousSourceRevision = mapper.sourceRevision(run.operationId(), sourceRevision.resultKey());
        sourceRevision.requireSuccessorOf(previousSourceRevision);
      }
    }
    if (continuous != null) {
      // 幂等查回、顺序和契约已检查。额度只拒绝尚未持久接纳的新位置。
      if (admission.retained >= continuous.maxRetainedPositions()) {
        throw new RunStartException("TIME_INPUT_RETENTION_QUOTA", 429);
      }
      if (event != null) admission.reserveDevice(event.entityKey());
    }

    // 来源修订、原始信封和位置同受运行父锁保护。任何一次写入失败都不消耗修订。
    if (sourceRevision != null) {
      if (previousSourceRevision == null) changed(mapper.insertSourceRevision(sourceRevision));
      else changed(mapper.advanceSourceRevision(previousSourceRevision, sourceRevision.revision()));
    }
    admission.storeMaterial(incoming);
    if (admission.bounded) {
      var observed = observedTime(request);
      if (observed != null) {
        try {
          mapper.observe(run.operationId(), observed.instant().toEpochMilli());
        } catch (ArithmeticException overflow) {
          throw new RunStartException("TIME_INPUT_OBSERVATION_OUT_OF_RANGE", 400);
        }
      }
    }
    // 后继记录使用当前事务的游标和保管量，批次失败时一起丢弃。
    admission.cursor = after;
    if (laneRetention != null) {
      admission.admittedPrefix = InputProgress.advancePrefix(admission.admittedPrefix, incoming);
      long position = incoming.laneSequence();
      if (position == continuous.lastPosition(continuous.segmentOf(position))) {
        admission.segmentSeals.add(new TimeInputMapper.SourceSegmentSeal(
            run.operationId(), incoming.laneId(), position, admission.admittedPrefix));
      }
      admission.retained++;
    }
    return new Admitted(incoming.receipt(after), true);
  }

  Receipt lookupReplay(Row run, Actor actor, Request request) {
    var binding = requireBinding(run);
    binding.requireSource(run, actor);
    binding.requireRevision(request.dependencies());
    var incoming = Material.of(run.operationId(), request);
    var known = knownReceipt(incoming);
    if (known != null) return known;
    var continuous = continuous(run);
    if (continuous != null) {
      var cursor = requireLane(run.operationId(), incoming.laneId());
      var journal = retentionState(binding, continuous).lanes().get(cursor.laneId());
      requireAvailablePosition(cursor, request, journal);
    }
    return null;
  }

  private Receipt knownReceipt(Material incoming) {
    return knownReceipt(incoming, mapper.material(incoming.operationId(), incoming.deliveryId()));
  }

  private Receipt knownReceipt(Material incoming, Material prior) {
    if (prior == null) return null;
    if (!prior.equals(incoming)) throw conflict("TIME_INPUT_DELIVERY_CONFLICT");
    return receipt(prior);
  }

  private static void requireAvailablePosition(Cursor cursor, Request request, RetentionLane lane) {
    InputProgress.requireLane(cursor, request);
    if (request.input().position().laneSequence() <= lane.releasedThrough()) {
      throw new RunStartException("TIME_INPUT_POSITION_RECLAIMED", 410);
    }
  }

  Receipt readReceipt(Row run, Actor actor, String deliveryId) {
    var binding = requireBinding(run);
    binding.requireSource(run, actor);
    var prior = mapper.material(run.operationId(), deliveryId);
    if (prior == null) throw new RunStartException("TIME_INPUT_RECEIPT_NOT_FOUND", 404);
    return receipt(prior);
  }

  ContinuousPolicy continuous(Row run) {
    if (run.planPayload() == null || !protectsContinuousSource(ExecutionPlanCodec.read(run.spec().frozen()))
        || bindingAbsent(run)) return null;
    return requirePolicy(run.operationId());
  }

  private static boolean protectsContinuousSource(ExecutionPlan plan) {
    return SamplePlanAdmission.usesContinuousTime(plan) || SamplePlanAdmission.usesStageExchangeTime(plan);
  }

  RetentionView retention(Row run) {
    var policy = continuous(run);
    if (policy == null) return null;
    var state = retentionState(requireBinding(run), policy);
    var summary = state.view().lanes().stream().map(cursor -> {
      long released = state.lanes().get(cursor.laneId()).releasedThrough();
      return new LaneRetention(cursor.laneId(), cursor.sourcePartition(), cursor.admitted(), cursor.settled(), released,
          cursor.admitted() - released, cursor.admitted() - cursor.settled());
    }).toList();
    long admitted = state.view().lanes().stream().mapToLong(Cursor::admitted).reduce(0L, Math::addExact);
    long settled = state.view().lanes().stream().mapToLong(Cursor::settled).reduce(0L, Math::addExact);
    boolean kafka = summary.stream().anyMatch(lane -> KafkaIngress.ownsSource(lane.sourcePartition()));
    return new RetentionView(policy, admitted, settled, state.retained(), admitted - settled,
        mapper.sourceKeyCount(run.operationId()), kafka ? kafkaKeyLimit(run.operationId()) : InputProgress.MAX_CONTINUOUS_KEYS,
        state.retained() >= policy.maxRetainedPositions(), summary);
  }

  List<DiscardCount> continuousDiscardCounts(Row run) {
    return continuous(run) == null ? null : List.copyOf(mapper.continuousDiscards(run.operationId()));
  }

  Map<String, Long> settledFrontiers(Row run) {
    var cut = new HashMap<String, Long>();
    view(requireBinding(run)).lanes().forEach(lane -> cut.put(lane.laneId(), lane.settled()));
    return Map.copyOf(cut);
  }

  SegmentPage segments(Row run, Actor actor, String laneId, long afterSegment, int limit) {
    if (afterSegment < 0) throw invalid("TIME_INPUT_SEGMENT_CURSOR_INVALID");
    requirePageSize(limit);
    var binding = requireBinding(run);
    binding.requireSource(run, actor);
    var policy = requireContinuous(run);
    var cursor = requireLane(run.operationId(), laneId);
    var journal = retentionState(binding, policy).lanes().get(laneId);
    long released = journal.releasedThrough();
    long admitted = cursor.admitted();
    if (admitted == released || afterSegment >= policy.segmentOf(admitted)) {
      return new SegmentPage(laneId, released, admitted, List.of(), null);
    }

    var page = new ArrayList<Segment>();
    long last = policy.segmentOf(admitted);
    long segment = Math.max(policy.segmentOf(released + 1), afterSegment + 1);
    while (page.size() < limit) {
      long from = policy.firstPosition(segment);
      long through = policy.lastPosition(segment);
      page.add(new Segment(segment, from, through, Math.min(admitted, through), Math.min(cursor.settled(), through)));
      if (segment == last) return new SegmentPage(laneId, released, admitted, page, null);
      segment++;
    }
    return new SegmentPage(laneId, released, admitted, page, segment - 1);
  }

  ReplayPage replay(Row run, Actor actor, String laneId, long segment, long afterPosition, int limit) {
    requirePageSize(limit);
    var binding = requireBinding(run);
    binding.requireSource(run, actor);
    var policy = requireContinuous(run);
    requireSegment(policy, segment);
    var cursor = requireLane(run.operationId(), laneId);
    var journal = retentionState(binding, policy).lanes().get(laneId);
    long first = policy.firstPosition(segment);
    long last = policy.lastPosition(segment);
    if (last <= journal.releasedThrough()) throw new RunStartException("TIME_INPUT_POSITION_RECLAIMED", 410);
    if (first > cursor.admitted()) throw new RunStartException("TIME_INPUT_SEGMENT_NOT_FOUND", 404);

    long after = afterPosition == 0 ? first - 1 : afterPosition;
    long through = Math.min(last, cursor.admitted());
    if (after < first - 1 || after > through) throw invalid("TIME_INPUT_REPLAY_CURSOR_INVALID");
    long position = after;
    var records = new ArrayList<Replay>();
    for (var material : mapper.sourceSegment(run.operationId(), laneId, after, through, limit)) {
      if (material.laneSequence() != ++position) throw conflict("TIME_RECOVERY_INPUT_MISSING");
      var original = verifyMaterial(binding, cursor, material);
      records.add(new Replay(original, material.receipt(cursor)));
    }
    if (records.size() != Math.min(limit, through - after)) throw conflict("TIME_RECOVERY_INPUT_MISSING");
    return new ReplayPage(laneId, segment, journal.releasedThrough(), records, position < through ? position : null);
  }

  private record RetentionState(View view, Map<String, RetentionLane> lanes, long retained) {}

  private RetentionState retentionState(Binding binding, ContinuousPolicy policy) {
    var current = view(binding);
    var prefix = InputProgress.retainedPrefix(policy, current.lanes(), mapper.retentionLanes(binding.operationId()));
    return new RetentionState(current, prefix.lanes(), prefix.retained());
  }

  private ContinuousPolicy requireContinuous(Row run) {
    var policy = continuous(run);
    if (policy == null) throw conflict("TIME_INPUT_CONTINUOUS_REQUIRED");
    return policy;
  }

  private ContinuousPolicy requirePolicy(String operation) {
    var policy = mapper.continuousPolicy(operation);
    if (policy == null) throw conflict("TIME_INPUT_RETENTION_STATE_MISSING");
    return policy.policy();
  }

  private static void requirePageSize(int limit) {
    if (limit < 1 || limit > InputProgress.MAX_SEGMENT_PAGE) {
      throw invalid("TIME_INPUT_PAGE_LIMIT");
    }
  }

  private static void requireSegment(ContinuousPolicy policy, long segment) {
    if (segment < 1 || segment > policy.segmentOf(Long.MAX_VALUE)) {
      throw invalid("TIME_INPUT_SEGMENT_INVALID");
    }
  }

  /** 持有运行行锁，且协调者已核对恢复基点及引用后调用。原材料与回收游标同事务。 */
  long reclaim(Row run, String laneId, long segment, long checkpointProtectedThrough) {
    return reclaim(run, laneId, segment, segment, checkpointProtectedThrough);
  }

  long reclaim(Row run, String laneId, long firstSegment, long lastSegment, long checkpointProtectedThrough) {
    return reclaim(run, laneId, firstSegment, lastSegment, checkpointProtectedThrough, ignored -> {});
  }

  long reclaim(Row run, String laneId, long firstSegment, long lastSegment, long checkpointProtectedThrough,
      Consumer<List<String>> beforeDeletingControls) {
    var policy = requireContinuous(run);
    requireSegment(policy, firstSegment);
    requireSegment(policy, lastSegment);
    var binding = requireBinding(run);
    var cursor = requireLane(run.operationId(), laneId);
    var journal = retentionState(binding, policy).lanes().get(laneId);
    long first = policy.firstPosition(firstSegment);
    long last = policy.lastPosition(lastSegment);
    if (last <= journal.releasedThrough()) return journal.releasedThrough();
    if (firstSegment > lastSegment || first - 1 != journal.releasedThrough()
        || last > cursor.settled() || last > checkpointProtectedThrough) {
      throw conflict("TIME_INPUT_SEGMENT_RETAINED");
    }

    var deliveries = new ArrayList<String>();
    var controls = new ArrayList<String>();
    String seal = mapper.sourceSegmentSeal(run.operationId(), laneId, last);
    if (seal != null && last == cursor.admitted() && !seal.equals(journal.admittedPrefix())) {
      throw conflict("TIME_RECOVERY_INPUT_PREFIX_MISMATCH");
    }
    // 升级前接纳的段可能无摘要，仍核对原有完整链。恢复路径始终核对未回收尾部。
    long verifyThrough = seal == null ? cursor.admitted() : last;
    String expectedPrefix = seal == null ? journal.admittedPrefix() : seal;
    String prefix = scanContinuousLane(binding, cursor, journal, last, verifyThrough, expectedPrefix, (material, request) -> {
      if (material.laneSequence() <= last) {
        deliveries.add(material.deliveryId());
        if (request.input().kind() != Kind.DATA) controls.add(material.deliveryId());
      }
    });
    if (!controls.isEmpty()) beforeDeletingControls.accept(controls);
    if (!deliveries.isEmpty()) mapper.removeDiscarded(run.operationId(), deliveries);
    if (mapper.deleteSourceSegment(run.operationId(), laneId, first - 1, last) != deliveries.size()) {
      throw conflict("TIME_RECOVERY_INPUT_MISSING");
    }
    changed(mapper.releaseSourcePrefix(journal, last, prefix));
    mapper.deleteSourceSegmentSealsThrough(run.operationId(), laneId, last);
    return last;
  }

  /** 供执行器在同一事务中核对前序与实际材料。由提交协调者消费，接入 HTTP 不调用。 */
  record Settlement(Binding binding, Material material, Cursor before, Cursor after, Long nextWatermarkMillis,
      RangeRow range, boolean finalInput, Long maximumObservedMillis, boolean continuous) {}

  /** 运行父锁内的连续 DATA 结算。已落帧的重试前缀由执行层查证，本对象只保管待结算后缀。 */
  final class DataBatchSettlement {
    private final Row run;
    private final long lastPosition;
    private List<Settlement> suffix;
    private int index;

    DataBatchSettlement(Row run, long lastPosition) {
      this.run = run;
      this.lastPosition = lastPosition;
    }

    Settlement next(Input record) {
      if (suffix == null) suffix = readSuffix(record);
      if (index == suffix.size()) throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");

      var proof = suffix.get(index++);
      if (!proof.material().deliveryId().equals(record.deliveryId().value())) {
        throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");
      }
      return proof;
    }

    private List<Settlement> readSuffix(Input record) {
      var binding = requireBinding(run);
      var lanes = new ArrayList<>(view(binding).lanes());
      var laneId = record.position().laneId().value();
      var first = lanes.stream().filter(lane -> laneId.equals(lane.laneId())).findFirst()
          .orElseThrow(() -> conflict("TIME_INPUT_LANE_NOT_REGISTERED"));
      if (lastPosition > first.admitted()) throw conflict("TIME_INPUT_NOT_ADMITTED");
      if (record.position().laneSequence() != first.settled() + 1 || lastPosition <= first.settled()) {
        throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");
      }

      int count = Math.toIntExact(lastPosition - first.settled());
      var materials = mapper.sourceSegment(run.operationId(), laneId, first.settled(), lastPosition, count);
      if (materials.size() != count) throw conflict("TIME_INPUT_MATERIAL_NOT_FOUND");
      var proofs = new ArrayList<Settlement>(count);
      var cursor = first;
      int laneIndex = lanes.indexOf(first);
      for (var material : materials) {
        if (material.request().input().kind() != Kind.DATA) throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");

        // DATA 不改变 Lane 模式或水位。用当前接管前沿为每帧重算对应的独立进度。
        lanes.set(laneIndex, cursor);
        var proof = settlement(new View(binding, lanes), cursor, material, null, true);
        proofs.add(proof);
        cursor = proof.after();
      }
      return List.copyOf(proofs);
    }

    void applyAfterFrameInsert() {
      if (index != 1) return;

      // 沿用新帧写入、Lane 更新、Unit 前沿更新的加锁顺序。整批最后一起提交，任意失败都撤回游标和新帧。
      var first = suffix.get(0);
      var last = suffix.get(suffix.size() - 1);
      changed(mapper.advanceSettlement(first.before(), last.after()));
      if (!Objects.equals(first.binding().safeWatermarkMillis(), last.nextWatermarkMillis())) {
        changed(mapper.advanceSafeWatermark(first.binding(), last.nextWatermarkMillis()));
      }
    }

    void requireComplete() {
      if (suffix != null && index != suffix.size()) throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");
    }
  }

  List<Settlement> pendingHeads(Row run) {
    var binding = mapper.binding(run.operationId());
    if (binding == null) return List.of();
    var current = view(binding);
    var open = current.lanes().stream().filter(lane -> lane.settled() < lane.admitted()).toList();
    if (open.isEmpty()) return List.of();

    var materials = mapper.pendingHeads(run.operationId(), open);
    if (materials.size() != open.size()) throw conflict("TIME_INPUT_MATERIAL_NOT_FOUND");
    var range = analysisRange(run);
    boolean continuous = continuous(run) != null;
    return materials.stream().map(material -> settlement(current, open.stream()
        .filter(lane -> lane.laneId().equals(material.laneId())).findFirst().orElseThrow(),
        material, range, continuous)).toList();
  }

  Settlement previewSettlement(Row run, String laneId, String deliveryId) {
    var binding = requireBinding(run);
    var current = view(binding);
    var prior = current.lanes().stream().filter(item -> item.laneId().equals(laneId)).findFirst()
        .orElseThrow(() -> conflict("TIME_INPUT_LANE_NOT_REGISTERED"));
    if (prior.settled() >= prior.admitted()) throw conflict("TIME_INPUT_NOT_ADMITTED");
    var material = mapper.materialAt(run.operationId(), laneId, prior.settled() + 1);
    if (material == null) throw conflict("TIME_INPUT_MATERIAL_NOT_FOUND");
    if (!material.deliveryId().equals(deliveryId)) throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");

    return settlement(current, prior, material, analysisRange(run), continuous(run) != null);
  }

  List<Settlement> lookAhead(Settlement head, int limit) {
    var lane = head.before();
    long through = Math.min(lane.admitted(), lane.settled() + limit);
    var data = new ArrayList<Settlement>();
    var prefix = mapper.sourceSegment(lane.operationId(), lane.laneId(), lane.settled(), through, limit);
    if (prefix.size() != through - lane.settled()) throw conflict("TIME_INPUT_MATERIAL_NOT_FOUND");

    long expected = lane.settled();
    for (var item : prefix) {
      if (item.laneSequence() != ++expected) throw conflict("TIME_INPUT_SETTLEMENT_OUT_OF_ORDER");
      var request = item.request();
      if (request.input().kind() != Kind.DATA) break;
      if (item.equals(head.material())) continue;
      head.binding().requireRevision(request.dependencies());
      // 独立键可以先提交。连续游标保持缺口，后面的时间控制信封仍不能越过它。
      data.add(new Settlement(head.binding(), item, lane, lane, head.binding().safeWatermarkMillis(),
          head.range(), false, null, head.continuous()));
    }
    return List.copyOf(data);
  }

  List<Settlement> followingBatchData(Settlement first, int limit) {
    var cursor = first.after();
    if (view(first.binding()).lanes().size() != 1 || cursor.settled() == cursor.admitted()) return List.of();

    long through = Math.min(cursor.admitted(), cursor.settled() + limit);
    var prefix = mapper.sourceSegment(cursor.operationId(), cursor.laneId(), cursor.settled(), through, limit);
    if (prefix.size() != through - cursor.settled()) throw conflict("TIME_INPUT_MATERIAL_NOT_FOUND");

    var projected = new ArrayList<Settlement>();
    for (var material : prefix) {
      // 只为连续 DATA 推导预计进度。实际游标仍由逐帧提交按顺序推进。
      if (material.request().input().kind() != Kind.DATA) break;
      var next = settlement(new View(first.binding(), List.of(cursor)), cursor, material, first.range(), first.continuous());
      projected.add(next);
      cursor = next.after();
    }
    return List.copyOf(projected);
  }

  private Settlement settlement(View current, Cursor prior, Material material, RangeRow range, boolean continuous) {
    var request = material.request();
    var binding = current.binding();
    binding.requireRevision(request.dependencies());
    var next = InputProgress.settle(prior, request);
    var projected = current.lanes().stream().map(cursor -> cursor.equals(prior) ? next : cursor).toList();
    boolean finalInput = range != null && request.input().kind() == Kind.INPUT_END
        && projected.stream().allMatch(lane -> lane.settledMode() == Mode.ENDED);
    Long watermark = InputProgress.safeWatermark(binding.safeWatermarkMillis(), projected);
    Long maximum = finalInput ? mapper.maximumObservation(binding.operationId()) : null;
    return new Settlement(binding, material, prior, next, watermark, range, finalInput, maximum, continuous);
  }

  TimestampValue analysisEnd(Row run) {
    var range = analysisRange(run);
    if (range == null) return null;
    var end = Instant.ofEpochMilli(range.endMillis());
    return new TimestampValue(end.getEpochSecond(), end.getNano());
  }

  String recoveryBasis(Row run, Map<String, Input> processed) {
    return recoveryBasis(run, processed, Map.of());
  }

  String recoveryBasis(Row run, Map<String, Input> processed, Map<String, Long> checkpointSettled) {
    return recoveryBasis(run, processed, checkpointSettled, Map.of());
  }

  String recoveryBasis(Row run, Map<String, Input> processed, Map<String, Long> checkpointSettled,
      Map<String, io.gewu.platform.control.domain.TimeExecution.PositionCompletion> completedBeyondCut) {
    var policy = continuous(run);
    if (policy != null) return continuousRecoveryBasis(run, policy, processed, checkpointSettled, completedBeyondCut);

    var binding = requireBinding(run);
    var view = view(binding);
    var parts = new ArrayList<String>();
    parts.add(WorkerPreparationCodec.write(view));
    var range = analysisRange(run);
    parts.add(WorkerPreparationCodec.write(range));
    Long observation = range == null ? null : mapper.maximumObservation(run.operationId());
    parts.add(WorkerPreparationCodec.write(observation));
    if (processed != null) {
      var positions = new HashMap<String, Long>();
      var settled = new HashMap<String, Long>();
      var rows = mapper.recoveryInputs(run.operationId(), 4097);
      if (rows.size() > 4096) throw conflict("TIME_RECOVERY_INPUT_LIMIT");
      for (var lane : view.lanes()) {
        positions.put(lane.laneId(), 0L);
        settled.put(lane.laneId(), lane.settled());
      }
      var discarded = new HashSet<>(mapper.discardedInputs(run.operationId(), 4097));
      var remaining = new HashMap<>(processed);
      var completions = new HashMap<>(completedBeyondCut);
      Long largest = null;
      for (var row : rows) {
        Long previous = positions.get(row.laneId());
        if (previous == null || row.laneSequence() != previous + 1) throw conflict("TIME_RECOVERY_INPUT_MISSING");
        var decoded = row.request();
        if (range != null) {
          var time = observedTime(decoded);
          if (time != null) {
            long millis = time.instant().toEpochMilli();
            if (largest == null || largest < millis) largest = millis;
          }
        }
        var frameInput = remaining.remove(row.deliveryId());
        boolean terminalDiscard = discarded.remove(row.deliveryId());
        if (decoded.input().kind() == Kind.DATA) {
          boolean contiguous = row.laneSequence() <= settled.get(row.laneId());
          boolean settledData = contiguous || completions.remove(row.deliveryId()) != null;
          if (settledData != (terminalDiscard || frameInput != null) || (terminalDiscard && frameInput != null)
              || (frameInput != null && !frameInput.equals(decoded.input()))) {
            throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
          }
        } else if (frameInput != null || terminalDiscard) {
          throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
        }
        positions.put(row.laneId(), row.laneSequence());
      }
      for (var lane : view.lanes()) {
        if (positions.get(lane.laneId()) != lane.admitted()) throw conflict("TIME_RECOVERY_INPUT_MISSING");
      }
      if (!remaining.isEmpty() || !discarded.isEmpty() || !completions.isEmpty()) {
        throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
      }
      if (!Objects.equals(observation, largest)) throw conflict("TIME_RECOVERY_OBSERVATION_MISSING");
    }
    return PackageDigest.ofBytes(String.join("\n", parts).getBytes(StandardCharsets.UTF_8)).value();
  }

  private String continuousRecoveryBasis(Row run, ContinuousPolicy policy, Map<String, Input> processed,
      Map<String, Long> checkpointSettled,
      Map<String, io.gewu.platform.control.domain.TimeExecution.PositionCompletion> completedBeyondCut) {
    var binding = requireBinding(run);
    var state = retentionState(binding, policy);
    var cursors = state.view().lanes();
    if (processed != null) {
      var discarded = new HashSet<>(mapper.discardedInputs(run.operationId(), policy.maxRetainedPositions() + 1));
      var remaining = new HashMap<>(processed);
      var completions = new HashMap<>(completedBeyondCut);
      for (var cursor : cursors) {
        var journal = state.lanes().get(cursor.laneId());
        long protectedThrough = checkpointSettled.getOrDefault(cursor.laneId(), 0L);
        if ((!checkpointSettled.isEmpty() && checkpointSettled.size() != cursors.size())
            || protectedThrough < journal.releasedThrough() || protectedThrough > cursor.settled()
            || (!checkpointSettled.isEmpty() && !checkpointSettled.containsKey(cursor.laneId()))) {
          throw conflict("TIME_RECOVERY_INPUT_CHECKPOINT_MISMATCH");
        }

        scanContinuousLane(binding, cursor, journal, journal.releasedThrough(), (material, original) -> {
          var frame = remaining.remove(material.deliveryId());
          boolean discard = discarded.remove(material.deliveryId());
          long position = material.laneSequence();
          if (original.input().kind() == Kind.DATA) {
            // 已折叠到可信基点的输入允许缺少旧帧。基点后的 DATA 仍逐条核对唯一结算证明。
            boolean ahead = completions.remove(material.deliveryId()) != null;
            boolean proofRequired = position > protectedThrough && position <= cursor.settled() || ahead;
            if ((proofRequired && frame == null && !discard)
                || (position > cursor.settled() && !ahead && (discard || frame != null))
                || (discard && frame != null) || (frame != null && !frame.equals(original.input()))) {
              throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
            }
          } else if (frame != null || discard) {
            throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
          }
        });
      }
      if (!remaining.isEmpty() || !discarded.isEmpty() || !completions.isEmpty()) {
        throw conflict("TIME_RECOVERY_INPUT_SETTLEMENT_PROOF_MISSING");
      }
    }

    // 围栏身份根据事务内积累的前缀固定。材料失踪时仍能生成相同围栏，候选必须等修复后复验。
    var journal = cursors.stream().map(lane -> state.lanes().get(lane.laneId())).toList();
    String canonical = WorkerPreparationCodec.write(List.of("continuous-time-source-basis-v1", state.view(), policy, journal));
    return PackageDigest.ofBytes(canonical.getBytes(StandardCharsets.UTF_8)).value();
  }

  private String scanContinuousLane(Binding binding, Cursor cursor, RetentionLane journal,
      long cutoff, BiConsumer<Material, Request> onMaterial) {
    return scanContinuousLane(binding, cursor, journal, cutoff, cursor.admitted(), journal.admittedPrefix(), onMaterial);
  }

  private String scanContinuousLane(Binding binding, Cursor cursor, RetentionLane journal,
      long cutoff, long verifyThrough, String expectedPrefix, BiConsumer<Material, Request> onMaterial) {
    long position = journal.releasedThrough();
    String prefix = journal.releasedPrefix();
    String atCutoff = cutoff == position ? prefix : null;
    while (position < verifyThrough) {
      var rows = mapper.sourceSegment(binding.operationId(), cursor.laneId(),
          position, verifyThrough, RECOVERY_PAGE_SIZE);
      long expected = Math.min(RECOVERY_PAGE_SIZE, verifyThrough - position);
      if (rows.size() != expected) throw conflict("TIME_RECOVERY_INPUT_MISSING");
      for (var material : rows) {
        if (material.laneSequence() != ++position) throw conflict("TIME_RECOVERY_INPUT_MISSING");
        var original = verifyMaterial(binding, cursor, material);
        prefix = InputProgress.advancePrefix(prefix, material);
        if (position == cutoff) atCutoff = prefix;
        onMaterial.accept(material, original);
      }
    }
    if (!prefix.equals(expectedPrefix) || atCutoff == null) {
      throw conflict("TIME_RECOVERY_INPUT_PREFIX_MISMATCH");
    }
    return atCutoff;
  }

  private static Request verifyMaterial(Binding binding, Cursor cursor, Material row) {
    var original = row.request();
    if (!binding.operationId().equals(row.operationId()) || !cursor.laneId().equals(row.laneId())
        || row.laneSequence() != original.input().position().sourcePosition()) {
      throw conflict("TIME_RECOVERY_INPUT_MISSING");
    }
    binding.requireRevision(original.dependencies());
    InputProgress.requireLane(cursor, original);
    return original;
  }

  private static TimestampValue observedTime(Request request) {
    return switch (request.input().kind()) {
      case WATERMARK -> request.input().watermark();
      case DATA -> EVENTS.decode(request.input().eventPayload()).eventTime();
      default -> null;
    };
  }

  void requireRecoveryInput(Row run, io.gewu.platform.plan.ExecutionRound.Input input) {
    var row = mapper.material(run.operationId(), input.deliveryId().value());
    if (row == null || !row.request().input().equals(input)) throw conflict("TIME_RECOVERY_INPUT_MISSING");
  }

  private RangeRow analysisRange(Row run) {
    if (!InputProgress.bounded(ExecutionPlanCodec.read(run.spec().frozen()))) return null;
    var range = mapper.analysisRange(run.operationId());
    if (range == null) throw conflict("TIME_ANALYSIS_RANGE_MISSING");
    return range;
  }

  void discard(Settlement proof, String reason) {
    changed(mapper.insertDiscard(new Discarded(proof.binding().operationId(), proof.material().deliveryId(), reason)));
    if (proof.continuous() && mapper.countContinuousDiscard(proof.binding().operationId(), reason) < 1) {
      throw conflict("TIME_INPUT_DISCARD_COUNTER_WRITE_FAILED");
    }
    applySettlement(proof);
  }

  void applySettlement(Settlement proof) {
    changed(mapper.advanceSettlement(proof.before(), proof.after()));
    if (!Objects.equals(proof.binding().safeWatermarkMillis(), proof.nextWatermarkMillis())) {
      changed(mapper.advanceSafeWatermark(proof.binding(), proof.nextWatermarkMillis()));
    }
  }

  void requireSettled(Row run) {
    var binding = mapper.binding(run.operationId());
    if (binding != null && view(binding).lanes().stream().anyMatch(lane -> lane.admitted() != lane.settled())) {
      throw conflict("TIME_INPUT_SETTLEMENT_REQUIRED");
    }
  }

  void requireEnded(Row run) {
    if (!view(requireBinding(run)).ended()) throw conflict("TIME_INPUT_END_PENDING");
    requireSettled(run);
  }

  boolean isSettled(Row run, String deliveryId) {
    var record = mapper.material(run.operationId(), deliveryId);
    return record != null && "SETTLED".equals(receipt(record).state());
  }

  private Binding requireBinding(Row run) {
    var binding = mapper.binding(run.operationId());
    if (binding == null) throw new RunStartException("TIME_INPUT_NOT_REGISTERED", 404);
    return binding;
  }

  private Cursor requireLane(String operation, String laneId) {
    var cursor = mapper.lane(operation, laneId);
    if (cursor == null) throw conflict("TIME_INPUT_LANE_NOT_REGISTERED");
    return cursor;
  }

  private View view(Binding binding) {
    var lanes = mapper.lanes(binding.operationId());
    InputProgress.requireDependencies(binding, lanes);
    return new View(binding, lanes);
  }

  private Receipt receipt(Material material) {
    var cursor = requireLane(material.operationId(), material.laneId());
    if (material.laneSequence() > cursor.admitted()) throw conflict("TIME_INPUT_ADMISSION_EVIDENCE_INCOMPLETE");
    return material.receipt(cursor);
  }

  private static void changed(int rows) {
    changed(rows, 1);
  }

  private static void changed(int rows, int expected) {
    if (rows != expected) throw new IllegalStateException("TIME_INPUT_ATOMIC_WRITE_FAILED");
  }

  private static RunStartException conflict(String code) {
    return new RunStartException(code, 409);
  }

  private static RunStartException invalid(String code) {
    return new RunStartException(code, 400);
  }
}
