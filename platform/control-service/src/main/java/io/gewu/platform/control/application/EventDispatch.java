package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.*;
import java.util.*;

import static io.gewu.platform.control.domain.RunTransfer.require;

/** 截止由控制授权的固定来源前缀驱动，绝不从系统当前时间推导分区进度。 */
public final class EventDispatch {
  private EventDispatch() {}

  public record Approval(String spaceId, String operationId, String fingerprint, String sourceTopicId,
                         long nextOffset, List<EventChannel.Mark> marks, long expiresAtMillis,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Long continueAt) {
    public Approval(String spaceId, String operationId, String fingerprint, String sourceTopicId,
                    long nextOffset, List<EventChannel.Mark> marks, long expiresAtMillis) {
      this(spaceId, operationId, fingerprint, sourceTopicId, nextOffset, marks, expiresAtMillis, null);
    }

    public Approval { marks = List.copyOf(marks); }
  }

  static Approval approved(Approval[] grants, Scope scope, SamplingChannel.Storage storage) {
    var rows = Arrays.stream(grants).filter(row -> scope.space().value().equals(row.spaceId())
        && scope.run().value().equals(row.operationId()) && storage.planFingerprint().equals(row.fingerprint())
        && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    require(rows.size() == 1, "EVENT_CUTOFF_REQUIRED");
    return rows.get(0);
  }

  static EventChannel.Start issue(SamplingLifecycle.Ready ready, WorkerPreparation.Receipt receipt,
      State state, SamplingChannel.Storage route, Approval approval, long until) {
    var command = ready.command();
    var snapshot = (AssetBindingSnapshot) ready.inputs().binding();
    var stream = snapshot.stream().ref();
    var source = "kafka." + route.clusterId() + "." + approval.sourceTopicId();
    require(route.runId().equals(command.runScope()) && command.spaceId().equals(route.spaceId())
        && command.plan().planFingerprint().value().equals(route.planFingerprint())
        && source.equals(stream.sourceInstanceId().value()), "EVENT_SOURCE_MISMATCH");

    var start = new EventChannel.Start(ready.worker().identity(), receipt, storage(command, route), writers(ready, state),
        Math.min(until, approval.expiresAtMillis()), approval.sourceTopicId(), approval.nextOffset(), approval.marks(),
        approval.continueAt());
    // 每个截止都必须覆盖原快照，不能从本机时钟、空闲或后续报文推定。
    var members = new HashSet<>(snapshot.members());
    for (var mark : start.marks()) {
      require(mark.plannedMillis() <= System.currentTimeMillis(), "EVENT_CUTOFF_INVALID");
      if (start.continueAt() == null || mark.nextOffset() == start.continueAt())
        require(members.remove(new Identity(mark.member())), "EVENT_CUTOFF_INVALID");
    }
    require(members.isEmpty(), "EVENT_MEMBER_MISSING");

    var config = command.plan().nodes().get(1).resolved().canonicalConfig().value();
    var window = (PublicValue.ObjectValue) config.values().get("window");
    start.requireWindows(Long.parseLong(((PublicValue.TextValue) window.values().get("startMillis")).value()),
        Long.parseLong(((PublicValue.TextValue) window.values().get("endMillis")).value()));
    return start;
  }

  static SamplingChannel.Storage storage(WorkerPreparation.Command command, SamplingChannel.Storage route) {
    // 权限以 operation 为范围，固定槽存储绑定原命令 runId。分区的 runScope 保持不变。
    return new SamplingChannel.Storage(route.spaceId(), command.runId(), route.planFingerprint(),
        route.clusterId(), route.sourceTopic(), route.sourcePartition(), route.startOffset(), route.journalTopic(),
        route.journalId(), route.validMillis(), route.subscriber(), route.maxRecords(), route.reserveBytes());
  }

  static List<SamplingChannel.Writer> writers(SamplingLifecycle.Ready ready, State state) {
    var command = ready.command();
    var writers = new ArrayList<SamplingChannel.Writer>();
    for (var stage : command.plan().stages()) {
      var grant = state.grants().stream().filter(g -> g.slot().stage().equals(stage.stageId())
          && g.slot().partition().value().equals("p0")).findFirst().orElseThrow();
      var partition = grant.origin().head().partition();
      require(partition.spaceId().value().equals(command.spaceId())
          && partition.runScope().value().equals(command.runScope())
          && partition.stageId().equals(stage.stageId()) && partition.partitionId().equals(grant.slot().partition())
          && grant.worker().equals(ready.worker().identity()) && grant.permit() != null
          && (writers.isEmpty() || grant.origin().format().equals(writers.get(0).format())),
          "INVALID_EVENT_WRITER");
      writers.add(new SamplingChannel.Writer(grant.origin().head(), grant.epoch(), grant.permit(),
          grant.origin().format(), writers.size(), 0));
    }
    require(writers.size() == state.grants().size(), "UNSUPPORTED_CHANNEL_LAYOUT");
    return List.copyOf(writers);
  }
}
