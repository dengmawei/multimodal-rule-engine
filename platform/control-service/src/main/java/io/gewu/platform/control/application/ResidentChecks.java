package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.RunTransfer.require;
import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.SamplingChannel.*;
import io.gewu.platform.plan.SamplingPlan;
import java.util.*;

/** 仅接受原命令、冻结目标和整组分区。停稳另需入口原头及独立交付核账。 */
final class ResidentChecks {
  private ResidentChecks() {}
  private record Route(String target, String revision) {}

  private static void check(boolean matches) { require(matches, "CHANNEL_RECEIPT_MISMATCH"); }

  static Resident verify(Start request, SamplingPlan.Description graph, ResidentReceipt receipt) {
    check(receipt != null && receipt.view() != null);
    var view = receipt.view();
    var phase = view.phase();
    boolean complete = phase == Phase.COMPLETED;
    boolean settled = complete || phase == Phase.STOPPED;
    check(request.digest().equals(view.request()) && request.segment().number() == view.generation()
        && view.observed() > 0 && view.observed() < request.until() && settled == (receipt.seal() != null));
    boolean early = phase == Phase.FAILED || phase == Phase.STOPPING;
    if (phase == Phase.STARTING || early && view.nextOffset() == null) {
      check(view.nextOffset() == null && view.readyAt() == null && view.stages().isEmpty()
          && view.targets().isEmpty() && view.point() == null);
      return view;
    }

    var storage = request.storage();
    check(view.nextOffset() != null);
    check(view.readyAt() == null ? (phase == Phase.STOPPED || early) && view.nextOffset() == request.segment().from()
        : view.readyAt() > 0 && view.readyAt() <= view.observed());
    check(view.nextOffset() >= request.segment().from()
        && view.nextOffset() <= storage.endOffsetExclusive()
        && (phase != Phase.DRAINING && !complete || view.nextOffset().equals(storage.endOffsetExclusive()))
        && (phase != Phase.READY || view.nextOffset() < storage.endOffsetExclusive())
        && (view.point() == null) == request.outputs().isEmpty());
    if (view.point() != null) {
      var point = view.point();
      check(point.position() >= 0 && point.observed() > 0 && point.observed() <= view.observed()
          && point.state() != null && "MISSING".equals(point.initial()) && Set.of("VALID", "EXPIRED", "MISSING", "INVALIDATED").contains(point.state())
          && (!complete || !"VALID".equals(point.state())));
    }

    var partitions = new HashMap<RuntimeCommit.Partition, Writer>();
    for (var writer : request.writers()) check(partitions.put(writer.origin().partition(), writer) == null);
    var heads = new HashMap<String, RuntimeCommit.Boundary>();
    for (var stage : view.stages()) {
      var head = stage.head();
      var writer = partitions.remove(head.partition());
      check(writer != null && stage.next() >= 0 && stage.next() <= head.commitSeq()
          && (head.commitSeq() == 0 ? head.equals(writer.origin()) : head.ownerEpoch() == writer.epoch())
          && heads.put(head.partition().stageId().value(), head) == null);
    }
    check(partitions.isEmpty());

    var routes = new HashMap<Route, RuntimeCommit.Boundary>();
    var immediate = new HashSet<Route>();
    for (var node : graph.nodes()) {
      if (node.role() != ExecutionPlan.Role.SINK) continue;
      check(node.writes().size() == 1 && heads.containsKey(node.stageId()));
      var write = node.writes().get(0);
      var key = new Route(write.resourceId(), write.bindingRevision());
      check(routes.put(key, heads.get(node.stageId())) == null);
      if ("EVERY_RESULT".equals(node.publication())) immediate.add(key);
    }
    var rows = new HashMap<Route, Destination>();
    for (var row : view.targets()) {
      var key = new Route(row.target(), row.revision());
      check(routes.containsKey(key) && rows.put(key, row) == null && row.backlog() >= 0
          && row.bytes() >= 0 && row.inFlight() >= 0 && row.inFlight() <= row.backlog()
          && row.active() >= 0 && row.active() <= 1 && row.unknown() >= 0
          && row.active() + (long) row.unknown() == row.inFlight() && row.confirmed() >= 0
          && row.oldestMillis() >= 0 && (row.backlog() == 0) == (row.bytes() == 0)
          && (!settled || row.active() == 0) && (!complete || row.backlog() == 0));
    }
    check(rows.size() == routes.size() && !rows.isEmpty()
        && rows.size() == request.writers().stream().filter(w -> w.deliveryEpoch() > 0).count());
    if (!settled) return view;

    var seal = receipt.seal();
    var ingress = seal.ingress();
    var origin = request.writers().get(0).origin().partition();
    check(ingress != null && ingress.partition().spaceId().equals(origin.spaceId())
        && ingress.partition().runScope().equals(origin.runScope())
        && ingress.partition().version().equals(origin.version())
        && ingress.partition().partitionId().equals(origin.partitionId())
        && ingress.partition().stageId().value().equals("channel-ingress"));
    check(ingress.commitSeq() == 0 ? seal.lastOffset() == null && view.nextOffset() == storage.startOffset()
        : seal.lastOffset() != null && seal.lastOffset() >= storage.startOffset()
            && seal.lastOffset() == view.nextOffset() - 1);
    for (var proof : seal.deliveries()) {
      var key = new Route(proof.target(), proof.revision());
      var target = rows.remove(key);
      // 逐条发布的单输入接收节点每帧有一份责任。原始来源可能稀疏，不能由此反推 Kafka 位点。
      check(target != null && routes.get(key).equals(proof.scanned()) && proof.pending() >= 0
          && (!immediate.contains(key) || proof.confirmed() == proof.scanned().commitSeq() - target.backlog())
          && proof.inFlight() == target.inFlight() && proof.confirmed() == target.confirmed()
          && target.backlog() == proof.pending() + (long) proof.inFlight());
    }
    check(rows.isEmpty());
    return view;
  }
}
