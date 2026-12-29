package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 固定逻辑计划供工作台、控制面和执行器使用。物理副本和当前归属不进入快照。 */
public record ExecutionPlan(Identity rules, PackageDigest graphFingerprint, PackageDigest planningInputFingerprint,
    PackageDigest planFingerprint, List<NodeSpec> nodes, List<StageSpec> stages, List<ExchangeSpec> exchanges,
    List<TerminalSpec> terminals,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    HttpReceipt alarmDelivery) {
  /** 旧构造没有旁路。连接到 mapping 的告警端口不参与通用终点分配。 */
  public ExecutionPlan(Identity rules, PackageDigest graphFingerprint, PackageDigest planningInputFingerprint,
                       PackageDigest planFingerprint, List<NodeSpec> nodes, List<StageSpec> stages,
                       List<ExchangeSpec> exchanges, List<TerminalSpec> terminals) {
    this(rules, graphFingerprint, planningInputFingerprint, planFingerprint, nodes, stages, exchanges, terminals, null);
  }

  public ExecutionPlan {
    Objects.requireNonNull(rules);
    if (alarmDelivery != null && !AlarmPlan.RULE.equals(rules))
      throw new IllegalArgumentException("ALARM_DELIVERY_SCOPE_MISMATCH");
    Objects.requireNonNull(graphFingerprint);
    Objects.requireNonNull(planningInputFingerprint);
    Objects.requireNonNull(planFingerprint);
    nodes = List.copyOf(nodes);
    stages = List.copyOf(stages);
    exchanges = List.copyOf(exchanges);
    terminals = List.copyOf(terminals);
  }

  public enum Role { SOURCE, OPERATOR, SINK }
  public enum Mode { FORWARD, KEY_BY, REBALANCE }
  public enum TerminalMode { DISCARD_AUDITED, HTTP_RECEIPT }

  public record Connector(Identity profile, PackageDigest descriptorDigest) {
    public Connector {
      Objects.requireNonNull(profile);
      Objects.requireNonNull(descriptorDigest);
    }
  }

  public record NodeSpec(ResolvedNode resolved, Revision catalogGeneration, Identity validationAttempt,
      Role role, Connector connector, PackageDigest resourceContextFingerprint,
      Map<Identity, ResourceSnapshot> resourceSnapshots) {
    public NodeSpec(ResolvedNode resolved, Revision catalogGeneration, Identity validationAttempt,
        Role role, Connector connector, PackageDigest resourceContextFingerprint) {
      this(resolved, catalogGeneration, validationAttempt, role, connector, resourceContextFingerprint, Map.of());
    }

    public NodeSpec {
      resourceSnapshots = Map.copyOf(resourceSnapshots);
    }
  }

  public record PortRef(Identity nodeId, Identity portId) {}
  public record PortMapping(Identity stagePortId, PortRef logicalPort, Identity logicalEdgeId) {}
  public record EdgeSpec(Identity edgeId, PortRef from, PortRef to, EventContract contract) {}

  /** nodeIds 是执行次序。阶段内仍保留原逻辑边。 */
  public record StageSpec(Identity stageId, List<Identity> nodeIds, Role role, NodeRequirements demands,
      List<PortMapping> inputPorts, List<PortMapping> outputPorts, List<EdgeSpec> internalEdges) {
    public StageSpec {
      nodeIds = List.copyOf(nodeIds);
      inputPorts = List.copyOf(inputPorts);
      outputPorts = List.copyOf(outputPorts);
      internalEdges = List.copyOf(internalEdges);
    }
  }

  public record ExchangeSpec(Identity exchangeId, EdgeSpec edge, Identity fromStage, Identity toStage,
      Identity outputStagePort, Identity inputStagePort, Mode mode, NodeRequirements.Partition targetPartition,
      Identity orderingProfile) {}

  /** 只公开目录定位与不可变资源摘要。网络位置、凭据和当前租约由宿主持有。 */
  public record HttpReceipt(Identity targetId, Revision bindingRevision, PackageDigest resourceDigest) {
    public HttpReceipt { List.of(targetId, bindingRevision, resourceDigest); }
  }

  public record TerminalSpec(PortRef output, TerminalMode mode,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      HttpReceipt receipt) {
    public TerminalSpec(PortRef output, TerminalMode mode) { this(output, mode, null); }

    public TerminalSpec {
      Objects.requireNonNull(output);
      Objects.requireNonNull(mode);
      if ((mode == TerminalMode.HTTP_RECEIPT) != (receipt != null))
        throw new IllegalArgumentException("PLAN_TERMINAL_BINDING_MISMATCH");
    }
  }
}
