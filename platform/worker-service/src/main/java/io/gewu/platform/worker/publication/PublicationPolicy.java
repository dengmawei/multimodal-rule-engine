package io.gewu.platform.worker.publication;

import static io.gewu.platform.worker.publication.PublicationPlan.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.sdk.ReceiptOutput;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * 每个输出节点和绑定对象一份有序状态。只产出候选，不持有可变进度、写权或网络客户端。
 * 由分区宿主在原批确认后安装，未知时只查原批。定时动作必须读取已提交视图。
 */
public final class PublicationPolicy {
  public enum Status {
    PUBLISHED, BUFFERED, UNCHANGED, NO_VALUE, NO_NEW_RESULT, INVALIDATED,
    MEMBER_LIMIT, BYTE_LIMIT, RATE_LIMIT, DUPLICATE
  }

  public record Sample(Identity outputId, TimestampValue eventTime, String fields,
      Map<String, TimestampValue> fieldTimes) {
    public Sample {
      fieldTimes = Collections.unmodifiableMap(new TreeMap<>(fieldTimes));
    }
  }

  /** 仅周期保留最近正文。变化策略只存选定字段的规范摘要。lastSent 是登记责任的时刻。 */
  public record State(PackageDigest scope, long clock, long lastTick, long lastSent,
      Identity lastInput, PackageDigest inputDigest, PackageDigest compared, Sample latest,
      boolean valid, boolean fresh, Status status) {}

  public record Decision(State state, Status status, List<Change> changes, List<PointUpdate> points,
      List<PartitionUpdate.Output> deliveries) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Identity SLOT = new Identity("publication-v1");
  private final PublicationPlan plan;

  public PublicationPolicy(PublicationPlan plan) {
    this.plan = plan;
  }

  public State initial() {
    return new State(plan.scope, -1, -1, -1, null, null, null, null, false, false, Status.NO_VALUE);
  }

  public State restore(Change change) {
    require(change.store() == Store.STATE && plan.node.equals(change.node()) && plan.object.equals(change.key())
        && SLOT.equals(change.slot()) && change.replacement() != null, "OUTPUT_STATE_MISMATCH");
    var state = WorkerPreparationCodec.read(PartitionUpdate.decode(change.replacement()), State.class);
    check(state, Math.max(0, state.clock()));
    if (state.latest() != null) {
      var latest = state.latest();
      require(latest.outputId().equals(state.lastInput()) && latest.eventTime() != null,
          "OUTPUT_STATE_MISMATCH");
      var fields = (ObjectValue) new PublicValueJsonCodec().decodeStored(latest.fields(), plan.fields);
      for (var value : fields.values().values())
        require(!(value instanceof ListValue list) || list.values().size() <= plan.maxMembers, "OUTPUT_STATE_LIMIT");
    }
    return state;
  }

  private void check(State state, long clock) {
    require(plan.scope.equals(state.scope()) && state.clock() >= -1
        && state.lastTick() >= -1 && state.lastTick() <= state.clock()
        && (state.lastTick() == -1 || plan.period > 0 && state.lastTick() % plan.period == 0)
        && state.lastSent() >= -1 && state.lastSent() <= state.clock() && state.status() != null
        && (state.lastInput() == null) == (state.inputDigest() == null)
        && (!state.valid() || state.lastInput() != null)
        && (state.latest() != null) == (state.valid() && plan.mode == Mode.PERIODIC)
        && (state.compared() != null) == (state.valid() && plan.mode == Mode.ON_CHANGE)
        && (!state.fresh() || state.latest() != null), "OUTPUT_STATE_MISMATCH");
    require(clock >= 0 && clock >= state.clock(), "OUTPUT_CLOCK_REGRESSION");
  }

  /** 输入身份由分区日志先查重，保留最近一次引用额外识别同身份异内容。时钟是冻结的处理时刻。 */
  public Decision accept(State before, Result result, EventRecord event, long clock,
      Supplier<ReceiptOutput.Intent> callback) {
    return accept(before, result, event, clock, callback, null, null);
  }

  /** 回调核对原有 SDK 事件身份。v2 正文和周期缓存使用带业务键与修订的结果身份，交付时不改写字节。 */
  public Decision accept(State before, Result result, EventRecord event, long clock,
      Supplier<ReceiptOutput.Intent> callback, RuntimeCommit.Partition partition, Identity domain) {
    plan.verifyInput(result, event);
    var output = event.eventId();
    if (partition != null) {
      var key = new RuntimeCommit.BusinessKey(domain, result.trigger().groupId());
      var row = new RuntimeCommit.Result(result.nodeId(), result.portId(), output, new Revision("1"),
          event.eventTime().instant().toEpochMilli(), null, List.of());
      output = RuntimeIdentities.outputId(partition, key, row);
    }
    var digest = PlanningFingerprint.of("publication-input-v1", event);
    if (output.equals(before.lastInput())) return duplicate(before, digest);
    check(before, clock);

    // 授权对象、源边、原事件与状态归属全部匹配后，才允许包接触输入。
    var fields = plan.verifyIntent(event, callback.get());
    if (fields.values().containsValue(NullValue.INSTANCE))
      return unavailable(before, output, digest, event.eventTime(), clock, Status.INVALIDATED);
    for (var value : fields.values().values()) {
      if (value instanceof ListValue list && list.values().size() > plan.maxMembers)
        return unavailable(before, output, digest, event.eventTime(), clock, Status.MEMBER_LIMIT);
    }

    PackageDigest compared = null;
    if (plan.mode == Mode.ON_CHANGE) {
      var selected = new TreeMap<String, PublicValue>();
      for (var name : plan.compare) selected.put(name, fields.field(name).value());
      compared = PlanningFingerprint.of("publication-compare-v1", new ObjectValue(selected));
      if (compared.equals(before.compared()))
        return decide(new State(plan.scope, clock, before.lastTick(), before.lastSent(), output, digest,
            compared, null, true, false, Status.UNCHANGED), null, null);
    }

    var sample = new Sample(output, event.eventTime(),
        new PublicValueJsonCodec().encodeCanonical(fields, plan.fields), plan.originalTimes(event));
    if (plan.mode == Mode.PERIODIC) {
      // 完整报文在计划时刻再校验，过大的字段不能替换为部分成员或回落到上一个样本。
      if (sample.fields().getBytes(UTF_8).length > plan.maxBytes)
        return unavailable(before, output, digest, event.eventTime(), clock, Status.BYTE_LIMIT);
      return decide(new State(plan.scope, clock, before.lastTick(), before.lastSent(), output, digest,
          null, sample, true, true, Status.BUFFERED), null, null);
    }

    return publish(before, result, sample, digest, compared, clock);
  }

  /** 上游过期等没有数值的动作也须有独立结果身份。失效只撤销当前分支，不产生空 HTTP 请求。 */
  public Decision invalidate(State before, Result result, TimestampValue at, long clock) {
    return invalidate(before, result, at, clock, null, null);
  }

  /** 有确切影响边时冻结原因与实际上游点。重试改变原因或来源视为同身份异文。 */
  public Decision invalidate(State before, Result result, TimestampValue at, long clock,
                             Identity reason, BusinessPointKey cause) {
    plan.verifyResult(result);
    require(cause == null && reason == null || plan.point && reason != null && cause != null
        && plan.partition.spaceId().equals(cause.spaceId()), "OUTPUT_CAUSE_MISMATCH");
    var digest = cause == null ? PlanningFingerprint.of("publication-invalid-v1", at)
        : PlanningFingerprint.of("publication-invalid-v2", List.of(at, reason, cause.spaceId(),
            cause.assetId(), cause.businessPointId()));
    if (result.outputId().equals(before.lastInput())) return duplicate(before, digest);
    check(before, clock);
    var decision = unavailable(before, result.outputId(), digest, at, clock, Status.INVALIDATED);
    if (cause == null || decision.points().isEmpty()) return decision;

    var point = decision.points().get(0);
    var body = (tools.jackson.databind.node.ObjectNode) JSON.readTree(PartitionUpdate.decode(point.payload()));
    body.put("invalidReason", reason.value()).set("cause", JSON.valueToTree(cause));
    var update = new PointUpdate(point.point(), point.binding(), PartitionUpdate.encode(JSON.writeValueAsBytes(body)));
    return new Decision(decision.state(), decision.status(), decision.changes(), List.of(update), List.of());
  }

  private Decision unavailable(State before, Identity output, PackageDigest digest, TimestampValue time,
      long clock, Status status) {
    PointUpdate point = null;
    if (plan.point && before.valid())
      point = point(body(new Sample(output, time, null, Map.of()), null), "INVALIDATED", output);
    return decide(new State(plan.scope, clock, before.lastTick(), before.lastSent(), output, digest,
        null, null, false, false, status), point, null);
  }

  private Decision duplicate(State state, PackageDigest digest) {
    require(plan.scope.equals(state.scope()) && digest.equals(state.inputDigest()), "OUTPUT_INPUT_CONFLICT");
    return new Decision(state, Status.DUPLICATE, List.of(), List.of(), List.of());
  }

  /** 每个计划时刻有自己的效果身份。重试使用原 PartitionUpdate.Output，不重新读最近值。 */
  public Trigger timer(long plannedAt) {
    require(plan.mode == Mode.PERIODIC && plannedAt >= 0 && plannedAt % plan.period == 0,
        "OUTPUT_TIMER_MISMATCH");
    return new Trigger(new Identity("publication-clock"), 0, plannedAt, plan.node, plan.object);
  }

  public Decision tick(State committed, long plannedAt) {
    var trigger = timer(plannedAt);
    if (plannedAt == committed.lastTick() && plan.scope.equals(committed.scope()))
      return new Decision(committed, Status.DUPLICATE, List.of(), List.of(), List.of());
    check(committed, plannedAt);
    if (!committed.valid() || !committed.fresh() && !plan.repeat) {
      var reason = committed.valid() ? Status.NO_NEW_RESULT : Status.NO_VALUE;
      return decide(new State(plan.scope, plannedAt, plannedAt, committed.lastSent(),
          committed.lastInput(), committed.inputDigest(), null, committed.latest(), committed.valid(), false,
          reason), null, null);
    }

    var result = new Result(plan.partition.spaceId(), plan.partition.runScope(), plan.node, trigger,
        new Identity("publication"), 0);
    return publish(committed, result, committed.latest(), committed.inputDigest(), null, plannedAt);
  }

  private Decision publish(State before, Result result, Sample sample, PackageDigest digest,
      PackageDigest compared, long clock) {
    boolean periodic = plan.mode == Mode.PERIODIC;
    var bytes = body(sample, periodic ? clock : null);
    Status status = Status.PUBLISHED;
    if (bytes.length > plan.maxBytes) status = Status.BYTE_LIMIT;
    else if (before.lastSent() >= 0 && clock - before.lastSent() < plan.minInterval) status = Status.RATE_LIMIT;

    if (status != Status.PUBLISHED) {
      return decide(new State(plan.scope, clock, periodic ? clock : before.lastTick(), before.lastSent(),
          sample.outputId(), digest, null, null, false, false, status), null, null);
    }

    var state = new State(plan.scope, clock, periodic ? clock : before.lastTick(), clock, sample.outputId(),
        digest, compared, periodic ? sample : null, true, false, status);
    if (plan.point) return decide(state, point(bytes, "VALUE", sample.outputId()), null);

    var delivery = new ResultDelivery(result, plan.target, PackageDigest.ofBytes(bytes));
    return decide(state, null, new PartitionUpdate.Output(delivery, PartitionUpdate.encode(bytes)));
  }

  private byte[] body(Sample sample, Long plannedAt) {
    return body(sample, plannedAt, plan.object, plan.units, plan.point);
  }

  static byte[] body(Sample sample, Long plannedAt, Identity object, Map<String, String> units, boolean point) {
    var body = new TreeMap<String, Object>();
    body.put("objectId", object.value());
    body.put("outputId", sample.outputId().value());
    body.put("eventTime", sample.eventTime());
    if (!sample.fieldTimes().isEmpty()) {
      body.put("fieldTimes", sample.fieldTimes());
      if (point) {
        body.put("resultTime", sample.eventTime());
        body.put("eventTime", sample.fieldTimes().values().iterator().next());
      }
    }
    if (plannedAt != null) body.put("plannedAt", plannedAt);
    if (sample.fields() != null) body.put("fields", JSON.readTree(sample.fields()));
    body.put("units", units);
    return JSON.writeValueAsBytes(body);
  }

  private PointUpdate point(byte[] body, String kind, Identity output) {
    return point(body, kind, output, plan.node, plan.target);
  }

  static PointUpdate point(byte[] body, String kind, Identity output, Identity node, Target target) {
    var updateId = PlanningFingerprint.of("publication-point-v1",
        List.of(output, node, target.targetId(), target.bindingVersion(), kind));
    var update = JSON.readTree(body).deepCopy();
    ((tools.jackson.databind.node.ObjectNode) update).put("kind", kind)
        .put("nodeId", node.value()).put("updateId", updateId.value());
    return new PointUpdate(target.targetId(), new Identity(target.bindingVersion().value()),
        PartitionUpdate.encode(JSON.writeValueAsBytes(update)));
  }

  private Decision decide(State state, PointUpdate point, PartitionUpdate.Output output) {
    var bytes = WorkerPreparationCodec.write(state).getBytes(UTF_8);
    require(bytes.length <= WorkerPreparationCodec.MAX_BYTES, "OUTPUT_STATE_LIMIT");
    var change = new Change(Store.STATE, plan.node, plan.object, SLOT, PartitionUpdate.encode(bytes));
    return new Decision(state, state.status(), List.of(change), point == null ? List.of() : List.of(point),
        output == null ? List.of() : List.of(output));
  }
}
