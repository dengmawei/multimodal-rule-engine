package io.gewu.platform.plan;

import static io.gewu.platform.plan.PartitionPlanner.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.RuntimeCommit;
import io.gewu.platform.contracts.RuntimeCommit.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 发布冻结的逻辑路由。只由完整候选生成，运行时不读取热度、资产现值或机器位置。 */
public final class LogicalPartitionPlan {
  private static final String FORMAT = "logical-partitions-v1";
  private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();

  private record Snapshot(String format, Request request, Candidate selected) {}
  private record Channel(Identity from, Identity to) {}
  private record Route(Identity domain, Map<Identity, Identity> links) {}

  private final Snapshot snapshot;
  private final Map<Identity, Map<BusinessKey, Identity>> partitions = new HashMap<>();
  private final Map<Channel, Route> routes = new HashMap<>();

  private LogicalPartitionPlan(Snapshot snapshot) {
    this.snapshot = snapshot;
    var domains = new HashMap<Identity, Identity>();
    for (var stage : snapshot.request().stages())
      domains.put(stage.stageId(), stage.partition().keyDomain());

    for (var layout : snapshot.selected().layouts()) {
      var index = new HashMap<BusinessKey, Identity>();
      for (var assignment : layout.assignments()) {
        var key = new BusinessKey(domains.get(layout.stageId()), assignment.key());
        index.put(key, new Identity("p" + assignment.partition()));
      }
      partitions.put(layout.stageId(), index);
    }

    for (var edge : snapshot.request().exchanges()) {
      var links = new HashMap<Identity, Identity>();
      for (var link : edge.links()) links.put(link.source(), link.destination());
      routes.put(new Channel(edge.fromStage(), edge.toStage()), new Route(domains.get(edge.toStage()), links));
    }
  }

  public static LogicalPartitionPlan freeze(Request request, Strategy strategy) {
    var selected = PartitionPlanner.evaluate(request, strategy);
    if (selected.conflict() != null) throw new IllegalArgumentException(selected.conflict().reason());
    return new LogicalPartitionPlan(new Snapshot(FORMAT, request, selected));
  }

  public Request request() { return snapshot.request(); }
  public Candidate selected() { return snapshot.selected(); }
  public String payload() { return JSON.writeValueAsString(snapshot); }

  public PackageDigest digest() {
    return PackageDigest.ofBytes(payload().getBytes(StandardCharsets.UTF_8));
  }

  /** 摘要由控制侧独立持有。重算只使用同版冻结依据，拒绝篡改、缺字段或算法漂移，绝不自动换路由。 */
  public static LogicalPartitionPlan read(PackageDigest expected, String payload) {
    if (!PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)).equals(expected))
      throw new IllegalArgumentException("PARTITION_DIGEST_MISMATCH");

    var stored = JSON.readValue(payload, Snapshot.class);
    if (!FORMAT.equals(stored.format())) throw new IllegalArgumentException("PARTITION_FORMAT_UNSUPPORTED");
    var plan = freeze(stored.request(), stored.selected().strategy());
    if (!plan.payload().equals(payload)) throw new IllegalArgumentException("PARTITION_SNAPSHOT_MISMATCH");
    return plan;
  }

  public Identity partition(Identity stage, BusinessKey key) {
    var index = partitions.get(stage);
    var partition = index == null ? null : index.get(key);
    if (partition == null) throw new IllegalArgumentException("PARTITION_KEY_OUT_OF_SCOPE");
    return partition;
  }

  /** 原键和触发由批内计算下标持有。交接须随上游帧共同提交，只有查证已提交才能派生 Transfer。 */
  public Handoff handoff(
      Partition source, List<Calculation> calculations, int index,
      Identity destinationStage, PackageDigest payloadDigest) {
    if (index < 0 || index >= calculations.size()) throw new IllegalArgumentException("INVALID_HANDOFF_INDEX");
    var calculation = calculations.get(index);
    if (calculation.triggerId() == null) throw new IllegalArgumentException("HANDOFF_TRIGGER_REQUIRED");
    var key = calculation.key();
    requireOwner(source, key);

    var route = routes.get(new Channel(source.stageId(), destinationStage));
    if (route == null) throw new IllegalArgumentException("PARTITION_EXCHANGE_MISSING");
    var destination = route.links().isEmpty() ? key : new BusinessKey(route.domain(), route.links().get(key.value()));
    return new Handoff(index, destinationStage, partition(destinationStage, destination), destination, payloadDigest);
  }

  /** 提交前或恢复时校验归属与原计算顺序。输入连续性、提交许可及跨来源接管顺序仍由宿主核验。 */
  public void requireFrame(RuntimeCommit frame) {
    var source = frame.predecessor().partition();
    for (var calculation : frame.calculations()) requireOwner(source, calculation.key());
    for (var action : frame.pendingActions()) requireOwner(source, action.key());

    int previous = -1;
    for (var route : frame.handoffs()) {
      if (route.calculationIndex() < previous) throw new IllegalArgumentException("HANDOFF_ORDER_CONFLICT");
      var expected = handoff(source, frame.calculations(), route.calculationIndex(),
          route.destinationStage(), route.payloadDigest());
      if (!expected.equals(route)) throw new IllegalArgumentException("HANDOFF_ROUTE_CONFLICT");
      previous = route.calculationIndex();
    }
  }

  private void requireOwner(Partition source, BusinessKey key) {
    if (!partition(source.stageId(), key).equals(source.partitionId()))
      throw new IllegalArgumentException("PARTITION_OWNER_MISMATCH");
  }
}
