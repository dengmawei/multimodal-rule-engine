package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.PointDiagnosis.*;
import io.gewu.platform.control.domain.PointRule.Material;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.RunDiagnostics.Frame;
import java.time.Instant;
import java.util.*;
import static io.gewu.platform.control.application.PartitionDelivery.*;

/** 只使用运行版的节点、连线和成员。未提供的成员按缺失保留，不缩小分母。 */
final class SamplingObservation {
  private SamplingObservation() {}

  static Map<String,Object> project(Map<String,Object> base, Material run, ExecutionPlan plan,
                                    Frame frame, long now, boolean allowed) {
    var description = SamplingPlan.compile(plan);
    var stage = frame.owner().partition().stageId().value();
    var selected = description.nodes().stream().filter(node -> node.nodeId().equals(frame.nodeId())
        && node.stageId().equals(stage)).findFirst().orElseThrow(PointRunObservations::missing);
    var refs = SamplingProtection.evidence(run).snapshots();
    var expected = new TreeSet<String>();
    for (var node : plan.nodes()) {
      if (node.role() != ExecutionPlan.Role.SOURCE) continue;
      node.resourceSnapshots().values().stream()
          .filter(resource -> refs.stream().anyMatch(ref ->
              ref.groupId().value().equals(frame.groupId()) && ref.contentDigest().equals(resource.contentDigest())))
          .forEach(resource -> expected.addAll(resource.description().values().keySet()));
    }
    if (expected.isEmpty()) throw PointRunObservations.missing();
    var types = new HashMap<String,String>();
    plan.nodes().forEach(n -> types.put(n.resolved().nodeId().value(), n.resolved().operatorType()));
    return assemble(base, frame, now, allowed, expected, selected, description, types);
  }

  static Map<String,Object> assemble(Map<String,Object> base, Frame frame, long now, boolean allowed,
      Set<String> expected, SamplingPlan.Node selected, SamplingPlan.Description plan, Map<String,String> types) {
    var members = new TreeMap<String,RunDiagnostics.Member>();
    for (var asset : expected) members.put(asset, new RunDiagnostics.Member(asset, RunDiagnostics.State.MISSING, null, null));
    for (var item : frame.members()) {
      if (!expected.contains(item.assetId())) throw PointRunObservations.missing();
      members.put(item.assetId(), item);
    }
    var missing = members.values().stream().anyMatch(m ->
        m.state() != RunDiagnostics.State.VALID && m.state() != RunDiagnostics.State.RECOVERED);
    var receipts = frame.deliveries().stream().map(progress -> {
      var target = progress.delivery().target();
      if (selected.writes().stream().noneMatch(w -> w.resourceId().equals(target.targetId().value())
          && w.bindingRevision().equals(target.bindingVersion().value()))) throw PointRunObservations.missing();
      return PointRunView.deliveryIdentity(new Status(progress, null, Hold.NONE));
    }).toList();
    var delivery = List.of("UNKNOWN", "PENDING", "ACKNOWLEDGED").stream()
        .filter(state -> receipts.stream().anyMatch(r -> state.equals(r.get("state")))).findFirst().orElse("NONE");
    boolean waiting = frame.nextDueAt() != null;
    boolean expired = now < frame.observedAt() || now >= frame.validUntil() || waiting && now >= frame.nextDueAt();
    String cause = expired ? "STALE" : missing ? "MISSING" : delivery.equals("ACKNOWLEDGED") ? "NONE" : delivery;
    String state = expired ? "STALE" : missing ? "WAITING" : waiting ? "WAITING_PERIOD"
        : delivery.equals("NONE") ? "NORMAL" : delivery;

    var row = new LinkedHashMap<>(base);
    row.put("groupId", frame.groupId());
    row.put("eventId", frame.eventId());
    row.put("nodeId", frame.nodeId());
    row.put("eventExpired", expired);
    row.put("frameObservedAt", Instant.ofEpochMilli(frame.observedAt()).toString());
    row.put("expectedMembers", expected.size());
    row.put("members", List.copyOf(members.values()));
    row.put("deliveries", receipts);
    row.put("delivery", delivery);
    row.put("calculation", expired ? "STALE" : missing ? "WAITING" : "NORMAL");
    row.put("commit", "COMMITTED");
    row.put("cause", cause);
    row.put("reason", switch (cause) {
      case "MISSING" -> "等待冻结成员的有效输入";
      case "STALE" -> "观测已过期，当前状态未知";
      case "UNKNOWN" -> "原尝试回执未知，请查证";
      case "PENDING" -> "已提交，等待交付";
      default -> waiting ? "等待周期，尚未登记交付" : "";
    });
    var boundary = new HashMap<>(PointRunView.frame(frame.head()));
    boundary.put("state", "COMMITTED");
    row.put("frames", List.of(boundary));
    row.put("nodes", plan.nodes().stream().map(n -> {
      var node = new LinkedHashMap<String,Object>();
      node.put("nodeId", n.nodeId());
      node.put("operatorType", types.get(n.nodeId()));
      node.put("state", n.equals(selected) ? state : "UNOBSERVED");
      if (n.equals(selected)) {
        if (waiting) node.put("nextDueAt", Instant.ofEpochMilli(frame.nextDueAt()).toString());
        if (!expired && allowed && frame.sampleAvailable()) node.put("captureAvailable", true);
      }
      return node;
    }).toList());
    row.put("edges", plan.routes().stream().map(route -> new Edge(route.edgeId(),
        new Port(route.fromNode(), route.fromPort()), new Port(route.toNode(), route.toPort()))).toList());
    return row;
  }
}
