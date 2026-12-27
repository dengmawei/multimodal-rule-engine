package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PlanningContractChecks;
import io.gewu.platform.json.PlanningWire;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 两阶段调用只发生在规划子进程。宿主使用同一约束再次校验回执。 */
final class NodePlanningPass {
  private static final String PORT_DISCOVERY = "PORT_DISCOVERY_V1";

  static PlanningWire.Response run(OperatorPlanner planner, PlanningWire.Request request, PackageDigest digest) {
    var document = new ConfigurationJsonCodec().canonicalize(request.configJson());
    require(document.json().equals(request.configJson()) && document.fingerprint().equals(request.configFingerprint()),
        "CONFIG_FINGERPRINT_MISMATCH");
    var config = new ConfigView(document.value());
    var checked = Objects.requireNonNull(planner.validateConfig(config));
    var diagnostics = new ArrayList<>(checked.diagnostics());
    if (!checked.valid()) return rejected(digest,request,"CONFIG_REJECTED",diagnostics);
    PortShape ports = discover(planner,request,config);
    if (request.phase() == PlanningWire.Phase.DISCOVER)
      return new PlanningWire.Response(digest,request.phase(),"OK",ports,null,diagnostics);
    require(ports.equals(ordered(request.discoveredPorts())),"PORT_SHAPE_UNSTABLE");
    checkInputs(ports,request.inputs());
    var resolved = Objects.requireNonNull(planner.resolve(request.context(),config,request.inputs()));
    checkResolved(request,config,ports,resolved);
    diagnostics.addAll(resolved.diagnostics());
    if (diagnostics.stream().anyMatch(d -> d.severity() == Diagnostic.Severity.ERROR))
      return rejected(digest,request,"NODE_REJECTED",diagnostics);
    return new PlanningWire.Response(digest,request.phase(),"OK",null,resolved,diagnostics);
  }

  private static PortShape discover(OperatorPlanner planner, PlanningWire.Request request, ConfigView config) {
    if (!request.dynamicPorts()) return ordered(request.fixedPorts());
    require(request.context().availableCapabilities().contains(PORT_DISCOVERY),"PORT_DISCOVERY_NOT_ADMITTED");
    require(planner instanceof PortDescriber,"PORT_DISCOVERY_REQUIRED");
    return ordered(((PortDescriber)planner).describePorts(config));
  }

  static PortShape ordered(PortShape shape) {
    require(shape != null && shape.ports().size() <= 256,"PORT_LIMIT");
    return new PortShape(shape.ports().stream().sorted(Comparator.comparing(PortContract::portId)).toList());
  }

  static void checkInputs(PortShape shape, InputContracts input) {
    var known = new HashSet<String>();
    for (var port : shape.ports()) {
      if (port.direction() != PortContract.Direction.INPUT) continue;
      known.add(port.portId());
      var edges = input.byPort().getOrDefault(port.portId(),List.of());
      require(edges.size() >= port.connections().min() && edges.size() <= port.connections().max(),
          "INPUT_CARDINALITY");
      for (var edge : edges) checkEvent("INPUT",port.requirement(),edge.contract());
    }
    require(known.containsAll(input.byPort().keySet()),"UNKNOWN_INPUT_PORT");
  }

  private static void checkEvent(String direction, PortContract.EventRequirement wanted, EventContract provided) {
    var mismatch = PlanningContractChecks.compare(wanted, provided);
    if (mismatch != null) throw new Rejected(direction + "_" + mismatch.code());
  }

  static void checkResolved(PlanningWire.Request request, ConfigView config, PortShape ports, ResolvedNode node) {
    require(node.nodeId().equals(request.context().nodeId()) && node.packageDigest().equals(request.packageDigest())
        && node.operatorType().equals(request.operatorType()),"RESOLVED_NODE_BINDING_MISMATCH");
    require(node.canonicalConfig().equals(config) && node.configFingerprint().equals(request.configFingerprint()),
        "RESOLVED_CONFIG_MISMATCH");
    require(ordered(node.portShape()).equals(ports),"PORT_SHAPE_UNSTABLE");
    if (ManagedProfile.requested(node)) {
      try {
        ManagedProfile.require(node, request.context().availableCapabilities());
      } catch (IllegalArgumentException invalid) {
        throw new Rejected(invalid.getMessage());
      }
    }
    require(request.context().availableCapabilities().containsAll(node.requiredCapabilities()),"PLANNING_CAPABILITY_MISSING");
    for (var port : ports.ports()) {
      if (port.direction() != PortContract.Direction.OUTPUT) continue;
      var output = node.outputContracts().get(port.portId());
      checkEvent("OUTPUT",port.requirement(),output);
      require(PlanningContractChecks.matchesInherited(port,output,request.inputs()),"INHERITED_CONTRACT_MISMATCH");
    }
    node.fixedDependencies().forEach((id,digest) -> {
      var snapshot = request.context().resources().get(id);
      require(snapshot != null && snapshot.contentDigest().equals(digest),"RESOLVED_RESOURCE_MISMATCH");
    });
  }

  static PlanningWire.Response rejected(PackageDigest digest,PlanningWire.Request request,String code,List<Diagnostic> diagnostics) {
    return new PlanningWire.Response(digest,request.phase(),code,null,null,diagnostics);
  }

  private static void require(boolean allowed,String code) {
    if (!allowed) throw new Rejected(code);
  }

  static final class Rejected extends IllegalArgumentException {
    Rejected(String code) { super(code); }
  }
}
