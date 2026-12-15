package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.WorkerPreparation.Command;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 有限样本的初始被动拓扑。Unit 身份不随运行分配改变，副本身份绑定实际会话。 */
public final class InitialUnitPreparation {
  private InitialUnitPreparation() {}

  public record Unit(String stageId,String unitId,String replicaId,String role) {
    public Unit {
      for (String id : List.of(stageId,unitId,replicaId)) new Identity(id);
      ExecutionPlan.Role.valueOf(role);
    }

    public static Unit singleton(String scope,String run,String stage,String role,String worker,String session) {
      for (String id : List.of(scope,run,stage,worker,session)) new Identity(id);
      return new Unit(stage,id("unit","singleton-v1",scope,stage),
          id("replica","sample-replica-v1",run,stage,worker,session),role);
    }

    public static Unit keyed(String scope,String run,String stage,String role,String worker,String session,String domain,String key) {
      var template=singleton(scope,run,stage,role,worker,session);
      return new Unit(stage, keyedUnitId(scope, stage, domain, key), template.replicaId(), role);
    }

    public static String keyedUnitId(String scope, String stage, String domain, String key) {
      new Identity(scope);
      new Identity(stage);
      new Identity(domain);
      new PackageDigest(key);
      return id("unit", "keyed-unit-v1", scope, stage, domain, key);
    }
  }

  public record Lane(String exchangeId,String fromUnitId,String toUnitId,String fromPortId,String toPortId) {
    public Lane {
      for (String id : List.of(exchangeId,fromUnitId,toUnitId,fromPortId,toPortId)) new Identity(id);
    }
  }

  public record Layout(List<Unit> units,List<Lane> lanes,String digest) {
    public Layout {
      units = List.copyOf(units);
      lanes = List.copyOf(lanes);
      new PackageDigest(digest);
      if (units.isEmpty()) throw new IllegalArgumentException("INITIAL_UNIT_LAYOUT_EMPTY");
    }

    public static Layout from(Command command) {
      var plan = command.plan();
      var selected = command.selectedStage(plan);
      if (selected.isPresent()) {
        var stage = selected.orElseThrow();
        var unit = Unit.singleton(command.runScope(), command.runId(), stage.stageId().value(), stage.role().name(),
            command.workerId(), command.sessionId());
        // 就绪回执只证明本副本已装配。跨阶段 Lane 仍由原运行计划和控制面持有。
        return new Layout(List.of(unit), List.of(),
            hash(List.of("stage-replica-layout-v1", command.digest(), unit.stageId(), unit.unitId(), unit.replicaId())));
      }
      var stages = new TreeMap<String,Unit>();
      for (var stage : plan.stages()) {
        var id = stage.stageId().value();
        var unit = Unit.singleton(command.runScope(),command.runId(),id,stage.role().name(),command.workerId(),command.sessionId());
        if (stages.put(id,unit)!=null) throw new IllegalArgumentException("INITIAL_UNIT_DUPLICATE_STAGE");
      }

      var exchanges = new TreeMap<String,Lane>();
      for (var exchange : plan.exchanges()) {
        var from = stages.get(exchange.fromStage().value());
        var to = stages.get(exchange.toStage().value());
        if (from==null || to==null || from.equals(to)) throw new IllegalArgumentException("INITIAL_UNIT_INVALID_LANE");
        var lane = new Lane(exchange.exchangeId().value(),from.unitId(),to.unitId(),exchange.outputStagePort().value(),
            exchange.inputStagePort().value());
        if (exchanges.put(lane.exchangeId(),lane)!=null) throw new IllegalArgumentException("INITIAL_UNIT_DUPLICATE_LANE");
      }

      var fields = new ArrayList<>(List.of("initial-unit-layout-v1",command.digest(),Integer.toString(stages.size())));
      for (var unit : stages.values()) fields.addAll(List.of(unit.stageId(),unit.unitId(),unit.replicaId(),unit.role()));
      fields.add(Integer.toString(exchanges.size()));
      for (var lane : exchanges.values())
        fields.addAll(List.of(lane.exchangeId(),lane.fromUnitId(),lane.toUnitId(),lane.fromPortId(),lane.toPortId()));
      return new Layout(List.copyOf(stages.values()),List.copyOf(exchanges.values()),hash(fields));
    }
  }

  public record Ready(String commandId,String sessionId,String commandDigest,String layoutDigest) {
    public Ready {
      for (String id : List.of(commandId,sessionId)) new Identity(id);
      new PackageDigest(commandDigest);
      new PackageDigest(layoutDigest);
    }

    public void require(Command command,Layout layout) {
      if (!commandId.equals(command.commandId()) || !sessionId.equals(command.sessionId())
          || !commandDigest.equals(command.digest()) || !layoutDigest.equals(layout.digest()))
        throw new IllegalArgumentException("INITIAL_UNIT_PROOF_MISMATCH");
    }
  }

  private static String id(String prefix,String... fields) {
    return prefix+"-"+hash(List.of(fields)).substring("sha256:".length());
  }
  private static String hash(List<String> fields) {
    return PackageDigest.ofBytes(String.join("\n",fields).getBytes(StandardCharsets.UTF_8)).value();
  }
}
