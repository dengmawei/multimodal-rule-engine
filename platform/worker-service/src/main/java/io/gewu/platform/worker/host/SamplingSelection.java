package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.util.*;

/** 安装时资产快照可包含其它场景的角色。只订阅来源解析过且在每个成员上均获准的点。 */
final class SamplingSelection {
  private SamplingSelection() {}

  static NodeSpec source(ExecutionPlan plan) {
    var sources = plan.nodes().stream().filter(node -> node.role() == Role.SOURCE).toList();
    if (sources.size() != 1) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
    return sources.get(0);
  }

  static List<IngressBranch> branches(NodeSpec source, MultiRoleSnapshot snapshot, int partition, long ttl) {
    var content = snapshot.content();
    if (content.streams().size() != 1) throw new IllegalArgumentException("SINGLE_STREAM_REQUIRED");
    var stream = content.streams().iterator().next().ref();
    var ref = snapshot.ref();
    var resource = source.resourceSnapshots().get(ref.groupId());
    var roles = source.resolved().outputContracts().keySet();
    if (source.role() != Role.SOURCE || roles.isEmpty() || resource == null
        || !resource.resourceId().equals(ref.groupId()) || resource.kind() != ResourceSnapshot.Kind.RELATION
        || !resource.permittedActions().contains("readPoints")
        || !ref.contentDigest().equals(resource.contentDigest())
        || !ref.contentDigest().equals(source.resolved().fixedDependencies().get(ref.groupId()))
        || !ref.spaceId().equals(stream.spaceId())
        || resource.description().values().size() != content.members().size())
      throw new SecurityException("GRAPH_SOURCE_MISMATCH");

    // 映射的唯一性由冻结契约保证。再核每个输出在本次授权投影中的业务点、设备、物理流和解析版本。
    var required = roles.stream().map(Identity::new).toList();
    if (!content.componentRoles().keySet().containsAll(required))
      throw new IllegalArgumentException("GRAPH_ROLE_MISSING");
    var members = content.members().keySet().stream().sorted(Comparator.comparing(Identity::value)).toList();
    for (var asset : members) {
      var member = object(resource.description(), asset.value());
      var points = object(member, "points");
      for (var role : required) {
        var binding = content.bindings().get(asset).get(role);
        var template = content.componentRoles().get(role);
        if (binding == null || !stream.equals(binding.stream()))
          throw new IllegalArgumentException("GRAPH_ROLE_MISSING");
        var point = object(points, role.value());
        var expected = Map.of("id", binding.point().businessPointId().value(), "point", template.pointCode().value(),
            "unit", template.unit(), "type", template.type().toString(), "device", binding.point().deviceId().value(),
            "space", stream.spaceId().value(), "source", stream.sourceInstanceId().value(),
            "stream", stream.streamId().value(), "revision", stream.streamRevision().value(),
            "parser", stream.parserRevision().value());
        expected.forEach((key, value) -> {
          if (!new TextValue(value).equals(point.values().get(key))) throw new SecurityException("GRAPH_POINT_DENIED");
        });
      }
    }

    var result = new ArrayList<IngressBranch>();
    for (var asset : members) {
      var devices = new TreeMap<String, List<Identity>>();
      for (var role : required) {
        var binding = content.bindings().get(asset).get(role);
        devices.computeIfAbsent(binding.point().deviceId().value(), ignored -> new ArrayList<>())
            .add(content.componentRoles().get(role).pointCode());
      }
      var inputs = devices.entrySet().stream().map(entry -> new IngressBranch.Input(
          new IngressBranch.Lane(partition, new Identity(entry.getKey())), entry.getValue())).toList();
      result.add(new IngressBranch(stream, asset, asset, RuntimeWindow.Policy.TIMELY,
          RuntimeWindow.ProgressSource.NONE, 0, ttl, inputs));
    }
    return List.copyOf(result);
  }

  static void requirePoints(NodeSpec spec, MultiRoleSnapshot snapshot, Frame frame) {
    var report = frame.reading().report();
    // 拆报时只要求本设备承担的获准角色。同报不得少传任一点，也不能夹带其它节点的点。
    var required = new HashSet<Identity>();
    var bindings = snapshot.content().bindings().get(frame.subject());
    if (bindings == null) throw new IllegalArgumentException("GRAPH_READING_MISMATCH");
    for (var name : spec.resolved().outputContracts().keySet()) {
      var role = new Identity(name);
      var binding = bindings.get(role);
      if (binding == null) throw new IllegalArgumentException("GRAPH_ROLE_MISSING");
      if (binding.stream().equals(report.position().stream()) && binding.point().deviceId().equals(report.deviceId()))
        required.add(snapshot.content().componentRoles().get(role).pointCode());
    }
    if (required.isEmpty() || required.size() != frame.points().size() || !required.containsAll(frame.points()))
      throw new IllegalArgumentException("GRAPH_READINGS_INCOMPLETE");
  }

  private static ObjectValue object(ObjectValue parent, String key) {
    if (parent.values().get(key) instanceof ObjectValue value) return value;
    throw new SecurityException("GRAPH_POINT_DENIED");
  }
}
