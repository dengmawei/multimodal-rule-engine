package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.*;
import java.util.*;

/** 规则控制修订单调递增。操作有独立身份，不能用相同版本名代替原运行或原请求。 */
public final class PointRule {
  private PointRule() {}

  public enum Action { PUBLISH, START, PAUSE, RESUME, STOP, ACTIVATE, ROLLBACK;

    public boolean transfer() { return this == ACTIVATE || this == ROLLBACK; }
  }
  public enum Status { IDLE, RUNNING, PAUSED, STOPPED }

  public record Intent(String requestId, Action action, String controlRevision, String graphId,
                       String graphRevision, String planFingerprint, String operationId,
                       String runScope, String version, String ownerEpoch) {
    public Intent {
      new Identity(requestId);
      new Revision(controlRevision);
      if (action == Action.PUBLISH || action == Action.START) {
        new Command(requestId, graphId, graphId, graphRevision, planFingerprint);
      } else {
        new Identity(operationId);
        new Identity(runScope);
        new Identity(version);
        new Revision(ownerEpoch);
      }
    }
  }

  /** 同一份计划分别由发布和实例持有。引用 ID 可从持有者与有序包清单恢复，撤销不影响其他持有者。 */
  public record Material(String owner, String actor, String graph, String revision, String fingerprint,
                         String digest, String payload, String snapshotBody, String version) {
    public ExecutionPlanCodec.Frozen frozen() {
      return ExecutionPlanCodec.fromStored(new PackageDigest(digest), payload);
    }

    public Command command() { return new Command(owner, graph, graph, revision, fingerprint); }

    public SnapshotRef ref(String space) {
      return PointAdmission.scope(ExecutionPlanCodec.read(frozen()), space).reference();
    }

    public AssetBindingSnapshot snapshot(String space) {
      var ref = ref(space);
      return new AssetBindingSnapshotJsonCodec().read(snapshotBody, ref,
          new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
    }

    public Material forRun(String operator) {
      return new Material("run-" + UUID.randomUUID(), operator, graph, revision, fingerprint,
          digest, payload, snapshotBody, version);
    }

    public Row row(Scope scope) {
      return row(scope, owner);
    }

    public Row row(Scope scope, String operation) {
      var spec = Spec.from(command(), frozen());
      return new Row(owner, scope.tenant(), scope.org(), scope.space(), actor, scope.service(),
          owner, graph, graph, revision, fingerprint, owner, operation, Phase.PREPARING, spec.fingerprint(),
          digest, payload, null);
    }

    public List<Reference> references() {
      var result = new ArrayList<Reference>();
      for (var binding : Spec.from(command(), frozen()).bindings()) {
        String id = owner + "-" + result.size();
        result.add(new Reference(owner, id, id, binding.digest(), binding.operatorType(),
            binding.catalogGeneration(), binding.validationAttemptId(), ReferenceState.PENDING));
      }
      return result;
    }
  }

  public record Scope(String tenant, String org, String space, String service) {
    public static Scope of(Actor actor) {
      return new Scope(actor.tenantId(), actor.orgId(), actor.spaceId(), actor.serviceActor());
    }
  }

  /** 旧日志永久按原版本解释。切点引用包含完整前驱摘要，换版只接续位置，不跨版本复用许可。 */
  public record Segment(String journal, long baseEpoch, long epoch,
                        PartitionCommit.Boundary start, PartitionCommit.Boundary end) {}

  public record State(Scope scope, String graph, long revision, Material published, Material run,
                      Status status, String reason, long epoch, String worker, String session,
                      List<Segment> history, Material rollback) {
    public State {
      history = history == null ? List.of() : List.copyOf(history);
    }

    public State(Scope scope, String graph, long revision, Material published, Material run,
                 Status status, String reason, long epoch, String worker, String session) {
      this(scope, graph, revision, published, run, status, reason, epoch, worker, session, List.of(), null);
    }

    public String operation() {
      return history.isEmpty() ? run == null ? null : run.owner() : history.get(0).journal();
    }

    public Segment previous() { return history.isEmpty() ? null : history.get(history.size() - 1); }
    public long baseEpoch() { return previous() == null ? 0 : previous().epoch(); }
    public Material destination(Action action) { return action == Action.ROLLBACK ? rollback : published; }

    public State transfer(Intent intent, Material acquired, WorkerPreparation.IdentityProof host, Segment sealed) {
      return transfer(intent, acquired, host, List.of(sealed));
    }

    public State transfer(Intent intent, Material acquired, WorkerPreparation.IdentityProof host, List<Segment> cuts) {
      require(intent);
      if (!intent.action().transfer() || cuts.isEmpty()) throw conflict();
      var segments = new ArrayList<>(history);
      segments.addAll(cuts);
      return new State(scope, graph, revision + 1, published, acquired, Status.RUNNING, null,
          Math.incrementExact(epoch), host.workerId(), host.sessionId(), segments,
          intent.action() == Action.ROLLBACK ? null : run);
    }

    public List<Action> actions() {
      return switch (status) {
        case RUNNING -> {
          var allowed = new ArrayList<>(List.of(Action.PAUSE, Action.STOP));
          if (!run.version().equals(published.version())) allowed.add(Action.ACTIVATE);
          if (rollback != null) allowed.add(Action.ROLLBACK);
          yield List.copyOf(allowed);
        }
        case PAUSED -> List.of(Action.RESUME, Action.STOP);
        default -> List.of();
      };
    }

    public void require(Intent intent) {
      if (!Long.toString(revision).equals(intent.controlRevision())) throw conflict();
      switch (intent.action()) {
        case PUBLISH -> {
          if (!graph.equals(intent.graphId())) throw conflict();
        }
        case START -> {
          if (published == null || !graph.equals(intent.graphId()) || !actions().isEmpty()
              || !published.revision().equals(intent.graphRevision())
              || !published.fingerprint().equals(intent.planFingerprint())) throw conflict();
        }
        default -> {
          if (!actions().contains(intent.action()) || !operation().equals(intent.operationId())
              || !operation().equals(intent.runScope()) || !run.version().equals(intent.version())
              || !Long.toString(epoch).equals(intent.ownerEpoch())) throw conflict();
        }
      }
    }

    public State transition(Intent intent, Material acquired, WorkerPreparation.IdentityProof host) {
      require(intent);
      return switch (intent.action()) {
        case PUBLISH -> {
          if ((published != null && acquired.version().equals(published.version()))
              || (run != null && acquired.version().equals(run.version()))) {
            throw new RunStartException("VERSION_ALREADY_PUBLISHED", 409);
          }
          yield new State(scope, graph, revision + 1, acquired, run, status, reason, epoch, worker, session, history, rollback);
        }
        case START -> new State(scope, graph, revision + 1, published, acquired, Status.RUNNING,
            null, 1, host.workerId(), host.sessionId());
        case RESUME -> new State(scope, graph, revision + 1, published, run, Status.RUNNING,
            null, epoch + 1, host.workerId(), host.sessionId(), history, rollback);
        case ACTIVATE, ROLLBACK -> throw new IllegalStateException("SEALED_BOUNDARY_REQUIRED");
        case PAUSE -> pause(null);
        case STOP -> new State(scope, graph, revision + 1, published, run, Status.STOPPED,
            null, epoch, worker, session, history, rollback);
      };
    }

    public State pause(String failure) {
      if (status != Status.RUNNING) throw conflict();
      return new State(scope, graph, revision + 1, published, run, Status.PAUSED,
          failure, epoch, worker, session, history, rollback);
    }
  }

  public static RunStartException conflict() { return new RunStartException("CONTROL_REVISION_CONFLICT", 409); }
}
