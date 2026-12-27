package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static io.gewu.platform.control.application.SamplingRuntimeWire.*;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 受管运行绑定到已正式启动的采样父槽。父槽失效、独立授权撤销、会话重启均禁止沿用写权。 */
public final class SamplingRuntimeSessions {
  private record Active(Scope scope, Identity actor, SamplingRuntimePlanner.Candidate candidate,
                        Prepared prepared, long until, List<AutoCloseable> attachments) {}

  private final SamplingRuntimePlanner planner;
  private final WorkerPreparationAuthority worker;
  private final ManagedRunHost host;
  private final ManagedRunLifecycle runs;
  private final PartitionAuthority partitions;
  private final Map<String, Active> sessions = new ConcurrentHashMap<>();

  public SamplingRuntimeSessions(SamplingRuntimePlanner planner, WorkerPreparationAuthority worker,
                                 ManagedRunHost host, ManagedRunLifecycle runs, PartitionAuthority partitions) {
    this.planner = planner;
    this.worker = worker;
    this.host = host;
    this.runs = runs;
    this.partitions = partitions;
  }

  /** 先取固定 Worker 的实际编码声明，再被动预留，第二次独立回读持久原点。此阶段没有写权。 */
  private Prepared reserve(SamplingRuntimePlanner.Candidate candidate, Identity version) {
    var ready = candidate.ready();
    var key = new Key(ready.worker().identity(), ready.command());
    var format = worker.format(key);
    require(key.host().sdkDigest().equals(format.packageDigest().value()), "SDK_MISMATCH");
    var plan = candidate.compiled();
    var snapshot = ready.inputs().snapshot();
    var request = new Reserve(key.host(), key.command(), version, format, plan.fingerprint(),
        plan.partitions().digest(), plan.partitions().payload(), ready.inputs().admission().receipts(),
        snapshot.ref(), new AssetBindingSnapshotJsonCodec().writeRoles(snapshot), candidate.target());
    var prepared = worker.reserve(request);
    prepared.receipt().require(key.command());
    require(WorkerPreparation.Receipt.OPERATORS_PREPARED.equals(prepared.receipt().state())
        && key.host().equals(prepared.reservation().session())
        && !prepared.origins().isEmpty() && prepared.origins().stream().allMatch(row -> format.equals(row.format()))
        && prepared.equals(worker.origins(key)), "PARTITION_RESTORE_MISMATCH");
    return prepared;
  }

  private boolean live(Active active) {
    var policy = host.policy(active.scope(), active.actor());
    return System.currentTimeMillis() < active.until() && policy.operations().contains(Operation.START)
        && planner.current(active.candidate());
  }

  /** 只有原运行、原版本、编译指纹及当前主体完全相符才允许签发。未知时保留原预留，禁止自动换请求。 */
  synchronized Decision start(String bearer, Scope scope, Identity actor, Identity request,
                              ManagedRunCommands.Confirmation input, long until) {
    require(input.operation() == Operation.START && "0".equals(input.revision()) && Boolean.TRUE.equals(input.confirmed()),
        "OPERATOR_CONFIRMATION_REQUIRED");
    var policy = host.policy(scope, actor);
    require(policy.operations().contains(Operation.START), "RUN_PREPARATION_REQUIRED");
    var candidate = planner.forOperation(bearer, scope.space().value(), scope.run().value());
    var ready = candidate.ready();
    var parent = ready.current().state();
    var compiled = candidate.compiled();
    require(scope.rules().equals(compiled.graph().rules()) && scope.space().equals(compiled.space())
        && parent.run().actor().equals(actor.value()) && parent.run().version().equals(input.version())
        && compiled.fingerprint().value().equals(input.fingerprint()), "PUBLISHED_PLAN_MISMATCH");

    var version = new Identity(input.version());
    var session = ready.worker().identity();
    var command = new Command(scope, request, 0, Operation.START, version, compiled.fingerprint(),
        session, null, null, true);
    var previous = runs.lookup(actor, command);
    if (previous.isPresent()) return previous.get();
    require(!sessions.containsKey(ready.command().commandId()), "WORKER_SESSION_CONFLICT");
    var prepared = reserve(candidate, version);
    var images = new HashMap<Slot, Image>();
    for (var origin : prepared.origins()) {
      var partition = origin.head().partition();
      require(images.put(new Slot(partition.stageId(), partition.partitionId()), origin.initial()) == null,
          "DUPLICATE_PARTITION");
    }
    var proof = new ManagedRunLifecycle.Evidence(compiled, new PackageDigest(session.sdkDigest()),
        prepared.origins().get(0).format(), List.of(), prepared.reservation(), Map.of(), images,
        prepared.restoreBytes());
    var active = new Active(scope, actor, candidate, prepared, Math.min(until, policy.expiresAtMillis()), new ArrayList<>());
    try (var ignored = host.prepare(actor, command, proof, () -> live(active))) {
      var decision = runs.execute(actor, command);
      if (!Operation.START.name().equals(decision.result())) {
        worker.release(new Key(session, ready.command()));
        return decision;
      }
      for (var grant : decision.state().grants())
        active.attachments().add(host.attach(session, grant.origin().head().partition(), () -> live(active)));
      sessions.put(ready.command().commandId(), active);
      return decision;
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception unknown) {
      throw new RunStartException("MANAGED_RESULT_UNKNOWN", 503);
    }
  }

  /** 固定会话回调仍须按申请时登记的完整槽回执匹配。任何查证只读原批，不能触发重发。 */
  public Reply callback(String operation, Call call, PackageDigest digest) {
    var active = sessions.get(call.receipt().commandId());
    if (active == null || !active.prepared().receipt().equals(call.receipt())
        || !active.prepared().reservation().session().equals(call.host())) throw new SecurityException();
    var scope = active.scope();
    var host = call.host();
    Authority owner = call.owner().authority();
    if ((call.frame() != null) != operation.equals("register") || (call.proof() != null) != operation.equals("settle")
        || (call.candidate() != null) != operation.equals("original")
        || (call.epoch() != null) != operation.equals("delivery")
        || (call.bindings() != null) != operation.equals("delivery")) throw new IllegalArgumentException();
    PartitionAuthority.Attempt result = null;
    switch (operation) {
      case "check" -> runs.requireCurrent(scope, host, owner);
      case "register" -> partitions.register(scope, host, owner, call.frame());
      case "settle" -> partitions.settle(scope, host, owner, call.proof());
      case "latest" -> result = partitions.latest(scope, host, owner).orElse(null);
      case "original" -> result = partitions.original(scope, host, owner, call.candidate()).orElse(null);
      case "delivery" -> partitions.checkDelivery(scope, host, owner, call.epoch(), call.bindings());
      default -> throw new IllegalArgumentException();
    }
    return new Reply(digest, result);
  }
}
