package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ResolvedNodeJson;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.NodeRequirements;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 平台内部持久计划。契约只保存一次，恢复边时从原输出端口取完整契约。 */
public final class ExecutionPlanCodec {
  private static final String SAMPLING_FORMAT = "execution-plan-storage-sampling-v1";
  private static final String EVENT_FORMAT = "execution-plan-storage-managed-window-v1";
  private static final String METER_FORMAT = "execution-plan-storage-meter-v1";
  private static final String POWER_FORMAT = "execution-plan-storage-power-v1";
  private static final String POWER_HTTP_FORMAT = "execution-plan-storage-power-http-v1";
  private static final String ALARM_FORMAT = "execution-plan-storage-group-alarm-v1";
  private static final String ALARM_HTTP_FORMAT = "execution-plan-storage-group-alarm-http-v1";
  private static final String LEGACY_FORMAT = "execution-plan-storage-v1";
  private static final String POINT_TIME_FORMAT = "execution-plan-storage-point-time-v1";
  private static final String CONTINUOUS_POINT_TIME_FORMAT = "execution-plan-storage-continuous-point-time-v1";
  private static final String STAGE_EXCHANGE_TIME_FORMAT = "execution-plan-storage-stage-exchange-time-v1";
  private static final String BOUNDED_STAGE_TIME_FORMAT = "execution-plan-storage-bounded-stage-time-v1";
  private static final String MODE_COVERAGE_FORMAT = "execution-plan-storage-mode-coverage-v1";
  private static final String STRICT_ASYNC_FORMAT = "execution-plan-storage-strict-async-v1";
  private static final String STAGE_EXCHANGE_NODE_PREFIX = "stage-exchange-node-v1:";
  private static final int MAX_BYTES = 1_048_576;
  private static final int RECENT_PLAN_LIMIT = 16;
  private static final Map<PackageDigest, VerifiedPlan> RECENT_PLANS = new LinkedHashMap<>(RECENT_PLAN_LIMIT, 0.75f, true);
  private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
          .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(MAX_BYTES).build())
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();

  private ExecutionPlanCodec() {}

  public record Frozen(PackageDigest digest,String payload) {
    public Frozen {
      Objects.requireNonNull(digest);
      if (!digest.equals(PackageDigest.ofBytes(bytes(payload))))
        throw new IllegalArgumentException("PLAN_PAYLOAD_DIGEST_MISMATCH");
    }
  }

  private record VerifiedPlan(Frozen frozen, ExecutionPlan plan) {}

  private record Wire(String format,String rules,String graphFingerprint,String planningInputFingerprint,String planFingerprint,
      List<NodeWire> nodes,List<StageWire> stages,List<ExchangeWire> exchanges,List<TerminalSpec> terminals,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      HttpReceipt alarmDelivery) {}
  private record NodeWire(String resolved,Revision catalogGeneration,Identity validationAttempt,Role role,Connector connector,
      PackageDigest resourceContextFingerprint) {}
  private record EdgeWire(Identity edgeId,PortRef from,PortRef to) {
    static EdgeWire of(EdgeSpec edge) { return new EdgeWire(edge.edgeId(),edge.from(),edge.to()); }

    EdgeSpec resolve(Map<Identity,NodeSpec> nodes) {
      var contract = required(nodes,from.nodeId()).resolved().outputContracts().get(from.portId().value());
      if (contract == null) throw new IllegalArgumentException("PLAN_PORT_CONTRACT_MISSING");
      return new EdgeSpec(edgeId,from,to,contract);
    }
  }
  private record StageWire(Identity stageId,List<Identity> nodeIds,Role role,List<PortMapping> inputPorts,
      List<PortMapping> outputPorts,List<EdgeWire> internalEdges) {}
  private record ExchangeWire(Identity exchangeId,EdgeWire edge,Identity fromStage,Identity toStage,
      Identity outputStagePort,Identity inputStagePort,Mode mode) {}

  public static Frozen freeze(ExecutionPlan plan) {
    verify(plan);
    String format = formatFor(plan);
    var wire = new Wire(format,plan.rules().value(),plan.graphFingerprint().value(),plan.planningInputFingerprint().value(),
        plan.planFingerprint().value(),
        plan.nodes().stream().map(node -> new NodeWire(writeResolved(format, node),node.catalogGeneration(),
            node.validationAttempt(),node.role(),node.connector(),node.resourceContextFingerprint())).toList(),
        plan.stages().stream().map(stage -> new StageWire(stage.stageId(),stage.nodeIds(),stage.role(),stage.inputPorts(),
            stage.outputPorts(),stage.internalEdges().stream().map(EdgeWire::of).toList())).toList(),
        plan.exchanges().stream().map(exchange -> new ExchangeWire(exchange.exchangeId(),EdgeWire.of(exchange.edge()),
            exchange.fromStage(),exchange.toStage(),exchange.outputStagePort(),exchange.inputStagePort(),exchange.mode())).toList(),
        plan.terminals(),plan.alarmDelivery());
    String payload = JSON.writeValueAsString(wire);
    return new Frozen(PackageDigest.ofBytes(bytes(payload)),payload);
  }

  public static Frozen fromStored(PackageDigest digest, String payload) {
    var cached = recent(digest, payload);
    return cached == null ? new Frozen(digest, payload) : cached.frozen();
  }

  public static ExecutionPlan read(Frozen frozen) {
    var cached = recent(frozen.digest(), frozen.payload());
    if (cached != null) return cached.plan();

    var decoded = readCanonical(frozen);
    synchronized (RECENT_PLANS) {
      RECENT_PLANS.put(frozen.digest(), new VerifiedPlan(frozen, decoded));
      if (RECENT_PLANS.size() > RECENT_PLAN_LIMIT) {
        var oldest = RECENT_PLANS.keySet().iterator();
        oldest.next();
        oldest.remove();
      }
    }
    return decoded;
  }

  private static VerifiedPlan recent(PackageDigest digest, String payload) {
    synchronized (RECENT_PLANS) {
      var cached = RECENT_PLANS.get(digest);
      // 只复用完整校验过的不可变计划。摘要及原始规范文本均须相同，每个运行仍独立核对自身绑定。
      return cached != null && cached.frozen().payload().equals(payload) ? cached : null;
    }
  }

  private static ExecutionPlan readCanonical(Frozen frozen) {
    var wire = JSON.readValue(frozen.payload(),Wire.class);
    if (ALARM_HTTP_FORMAT.equals(wire.format()) != (wire.alarmDelivery() != null))
      throw new IllegalArgumentException("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH");
    if (!LEGACY_FORMAT.equals(wire.format()) && !POINT_TIME_FORMAT.equals(wire.format())
        && !CONTINUOUS_POINT_TIME_FORMAT.equals(wire.format()) && !storesStageResources(wire.format())) {
      throw new IllegalArgumentException("PLAN_STORAGE_FORMAT_UNSUPPORTED");
    }
    var nodes = new LinkedHashMap<Identity,NodeSpec>();
    for (var node : wire.nodes()) {
      var stored = readResolved(wire.format(), node.resolved());
      var resolved = stored.resolved();
      unique(nodes,resolved.nodeId(),new NodeSpec(resolved,node.catalogGeneration(),node.validationAttempt(),node.role(),
          node.connector(),node.resourceContextFingerprint(),stored.resources()));
    }
    var stages = new LinkedHashMap<Identity,StageSpec>();
    for (var stage : wire.stages()) {
      if (stage.nodeIds().isEmpty()) throw new IllegalArgumentException("PLAN_EMPTY_STAGE");
      var demands = required(nodes,stage.nodeIds().get(0)).resolved().requirements();
      unique(stages,stage.stageId(),new StageSpec(stage.stageId(),stage.nodeIds(),stage.role(),demands,stage.inputPorts(),
          stage.outputPorts(),stage.internalEdges().stream().map(edge -> edge.resolve(nodes)).toList()));
    }
    var exchanges = wire.exchanges().stream().map(exchange -> {
      var demands = required(stages,exchange.toStage()).demands();
      return new ExchangeSpec(exchange.exchangeId(),exchange.edge().resolve(nodes),exchange.fromStage(),exchange.toStage(),
          exchange.outputStagePort(),exchange.inputStagePort(),exchange.mode(),demands.partition(),demands.orderingProfile());
    }).toList();
    var plan = new ExecutionPlan(new Identity(wire.rules()),new PackageDigest(wire.graphFingerprint()),
        new PackageDigest(wire.planningInputFingerprint()),new PackageDigest(wire.planFingerprint()),
        List.copyOf(nodes.values()),List.copyOf(stages.values()),exchanges,wire.terminals(),wire.alarmDelivery());
    if (!formatFor(plan).equals(wire.format())) {
      throw new IllegalArgumentException("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH");
    }
    // 比较重建后的标准字节，拒绝忽略字段、默认值和无法被原协议无损恢复的结构。
    if (!freeze(plan).equals(frozen)) throw new IllegalArgumentException("PLAN_PAYLOAD_NOT_CANONICAL");
    return plan;
  }

  private static String formatFor(ExecutionPlan plan) {
    if (EventPlan.uses(plan)) return EVENT_FORMAT;
    if (AlarmPlan.uses(plan)) return plan.alarmDelivery() == null ? ALARM_FORMAT : ALARM_HTTP_FORMAT;
    if (MeterPlan.uses(plan)) return METER_FORMAT;
    if (PowerPlan.uses(plan)) return PowerPlan.receipt(plan) == null ? POWER_FORMAT : POWER_HTTP_FORMAT;
    if (SamplingPlan.uses(plan)) return SAMPLING_FORMAT;
    if (StrictAsyncPlan.uses(plan)) return STRICT_ASYNC_FORMAT;
    // 旧读取器先拒绝未知格式，避免把新时间计划当作白名单中普通的旧样本计划。
    if (plan.nodes().stream().anyMatch(node ->
        NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1.equals(node.resolved().requirements().time().profile()))) {
      return MODE_COVERAGE_FORMAT;
    }
    if (SamplePlanAdmission.usesBoundedStageTime(plan)) return BOUNDED_STAGE_TIME_FORMAT;
    if (SamplePlanAdmission.usesStageExchangeTime(plan)) return STAGE_EXCHANGE_TIME_FORMAT;
    if (SamplePlanAdmission.usesContinuousTime(plan)) return CONTINUOUS_POINT_TIME_FORMAT;
    boolean usesPointTime = plan.nodes().stream().anyMatch(node ->
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1.equals(node.resolved().requirements().time().profile()));
    return usesPointTime ? POINT_TIME_FORMAT : LEGACY_FORMAT;
  }

  private static boolean storesStageResources(String format) {
    if (POWER_FORMAT.equals(format) || POWER_HTTP_FORMAT.equals(format)) return true;
    if (EVENT_FORMAT.equals(format) || ALARM_FORMAT.equals(format) || ALARM_HTTP_FORMAT.equals(format)
        || METER_FORMAT.equals(format)) return true;
    return SAMPLING_FORMAT.equals(format) || STAGE_EXCHANGE_TIME_FORMAT.equals(format) || BOUNDED_STAGE_TIME_FORMAT.equals(format)
        || MODE_COVERAGE_FORMAT.equals(format) || STRICT_ASYNC_FORMAT.equals(format);
  }

  private static String writeResolved(String format, NodeSpec node) {
    if (storesStageResources(format)) {
      return STAGE_EXCHANGE_NODE_PREFIX + ResolvedNodeJson.writeStageExchange(
          new ResolvedNodeJson.StageExchangeNode(node.resolved(), node.resourceSnapshots()));
    }
    return ResolvedNodeJson.write(node.resolved());
  }

  private static ResolvedNodeJson.StageExchangeNode readResolved(String format, String payload) {
    boolean stageExchange = payload != null && payload.startsWith(STAGE_EXCHANGE_NODE_PREFIX);
    if (stageExchange != storesStageResources(format)) {
      throw new IllegalArgumentException("PLAN_STORAGE_FORMAT_PROFILE_MISMATCH");
    }
    if (stageExchange) {
      return ResolvedNodeJson.readStageExchange(payload.substring(STAGE_EXCHANGE_NODE_PREFIX.length()));
    }
    return new ResolvedNodeJson.StageExchangeNode(ResolvedNodeJson.read(payload), Map.of());
  }

  private static void verify(ExecutionPlan plan) {
    if (plan.nodes().isEmpty() || plan.nodes().size()>32 || plan.stages().size()>32 || plan.terminals().size()>32)
      throw new IllegalArgumentException("PLAN_NODE_OR_STAGE_LIMIT");
    SamplePlanAdmission.verifyContinuousTimeRequirements(plan);
    if (EventPlan.uses(plan)) EventPlan.verify(plan);
    else if (AlarmPlan.uses(plan)) AlarmPlan.verifyStored(plan);
    else if (MeterPlan.uses(plan)) MeterPlan.verify(plan);
    else if (PowerPlan.uses(plan)) PowerPlan.verify(plan);
    else if (StrictAsyncPlan.uses(plan)) StrictAsyncPlan.verify(plan);
    else if (SamplePlanAdmission.usesBoundedStageTime(plan)) BoundedStagePlan.verify(plan);
    else if (SamplePlanAdmission.usesStageExchangeTime(plan)) SamplePlanAdmission.verifyStageExchangeContract(plan);
    else if (!SamplingPlan.uses(plan) && plan.nodes().stream().anyMatch(node -> !node.resourceSnapshots().isEmpty()))
      throw new IllegalArgumentException("PLAN_RESOURCE_SNAPSHOTS_UNSUPPORTED");
    for (var node : plan.nodes())
      if (node.role()==null || node.catalogGeneration()==null || node.validationAttempt()==null
          || node.resourceContextFingerprint()==null || (node.role()==Role.OPERATOR)!=(node.connector()==null))
        throw new IllegalArgumentException("PLAN_NODE_BINDING_INVALID");
    var edges = new ArrayList<EdgeSpec>();
    var routes = new HashMap<Identity,Mode>();
    var inline = new HashSet<Identity>();
    for (var stage : plan.stages()) {
      for (var edge : stage.internalEdges()) {
        edges.add(edge);
        unique(routes,edge.edgeId(),Mode.FORWARD);
        inline.add(edge.edgeId());
      }
    }
    for (var exchange : plan.exchanges()) {
      edges.add(exchange.edge());
      unique(routes,exchange.edge().edgeId(),exchange.mode());
    }
    if (edges.size()>128) throw new IllegalArgumentException("PLAN_EDGE_LIMIT");
    ExecutionPlanVerifier.verifyStored(plan,plan.nodes(),edges,plan.terminals(),routes,inline);
    if (SamplingPlan.uses(plan)) SamplingPlan.compile(plan);
  }

  private static <T> T required(Map<Identity,T> rows,Identity id) {
    var row = rows.get(id);
    if (row == null) throw new IllegalArgumentException("PLAN_ID_NOT_FOUND");
    return row;
  }

  private static <T> void unique(Map<Identity,T> rows,Identity id,T value) {
    if (rows.putIfAbsent(Objects.requireNonNull(id),Objects.requireNonNull(value))!=null)
      throw new IllegalArgumentException("PLAN_ID_DUPLICATE");
  }

  private static byte[] bytes(String payload) {
    if (payload==null || payload.length()>MAX_BYTES || !StandardCharsets.UTF_8.newEncoder().canEncode(payload))
      throw new IllegalArgumentException("PLAN_PAYLOAD_LIMIT");
    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
    if (bytes.length>MAX_BYTES) throw new IllegalArgumentException("PLAN_PAYLOAD_LIMIT");
    return bytes;
  }
}
