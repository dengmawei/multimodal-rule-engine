package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Partition;
import io.gewu.platform.control.application.ManagedRunLifecycle.Evidence;
import io.gewu.platform.control.domain.RunTransfer.*;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.*;
import static io.gewu.platform.control.domain.RunTransfer.require;

/** 本机受信准入宿主持有租约及被动恢复证明。重启丢失预留即停止准入，不能从浏览器重建。 */
public final class ManagedRunHost implements ManagedRunLifecycle.AuthoritySource {
  public record Policy(String tenantId, String orgId, String spaceId, String serviceActor, String actorId,
                       String ruleId, String runId, long expiresAtMillis, Set<Operation> operations) {
    public Policy {
      for (var id : List.of(tenantId, orgId, spaceId, serviceActor, actorId, ruleId, runId)) new Identity(id);
      operations = Set.copyOf(operations);
    }
    boolean matches(Scope scope) {
      return spaceId.equals(scope.space().value()) && ruleId.equals(scope.rules().value())
          && runId.equals(scope.run().value());
    }
  }

  private record Key(Scope scope, Identity request) {}
  private record Prepared(Identity actor, Command command, Evidence proof, BooleanSupplier valid) {}
  private record Session(IdentityProof worker, Partition partition) {}
  private final Map<Key, Prepared> prepared = new ConcurrentHashMap<>();
  private final Map<Session, BooleanSupplier> writers = new ConcurrentHashMap<>();
  private final Supplier<Policy[]> policies;
  private final Clock clock;

  public ManagedRunHost(Supplier<Policy[]> policies, Clock clock) {
    this.policies = policies;
    this.clock = clock;
  }

  Policy policy(Scope scope, Identity actor) {
    var matches = Arrays.stream(policies.get()).filter(p -> p.matches(scope)
        && p.expiresAtMillis() > clock.millis()).toList();
    // 同一空间和运行不可通过第二个租户或组织的配置读取。
    if (matches.stream().map(p -> List.of(p.tenantId(), p.orgId(), p.serviceActor())).distinct().count() != 1)
      throw new SecurityException();
    var user = matches.stream().filter(p -> p.actorId().equals(actor.value())).toList();
    if (user.size() != 1) throw new SecurityException();
    return user.get(0);
  }

  @Override public void authorize(Identity actor, Command command) {
    if (!policy(command.scope(), actor).operations().contains(command.operation())) throw new SecurityException();
    var approval = prepared.get(new Key(command.scope(), command.request()));
    if (approval != null && !actor.equals(approval.actor())) throw new SecurityException();
  }

  /** 注册必须发生在控制事务外。valid 仅检查本地持有者、冻结头和停领标记，不能发起远程调用。 */
  public AutoCloseable prepare(Identity actor, Command command, Evidence proof, BooleanSupplier valid) {
    authorize(actor, command);
    var key = new Key(command.scope(), command.request());
    var value = new Prepared(actor, command, Objects.requireNonNull(proof), Objects.requireNonNull(valid));
    require(command.operation() != Operation.REVOKE && command.confirmed() && valid.getAsBoolean(),
        "RUN_PREPARATION_REQUIRED");
    require(prepared.putIfAbsent(key, value) == null, "COMMAND_CONFLICT");
    return () -> prepared.remove(key, value);
  }

  Command command(Scope scope, Identity actor, Identity request) {
    var value = prepared.get(new Key(scope, request));
    require(value != null && value.actor().equals(actor), "RUN_PREPARATION_REQUIRED");
    return value.command();
  }

  @Override public Evidence evidence(Command command, State state) {
    var value = prepared.get(new Key(command.scope(), command.request()));
    require(value != null && command.equals(value.command()) && value.valid().getAsBoolean(),
        "RUN_PREPARATION_REQUIRED");
    return value.proof();
  }

  @Override public void verify(Command command, Evidence proof) {
    var value = prepared.get(new Key(command.scope(), command.request()));
    require(value != null && command.equals(value.command()) && proof == value.proof()
        && value.valid().getAsBoolean(), "RUN_PREPARATION_EXPIRED");
  }

  /** 固定 Worker 认证会话关闭或停领时同步失效。运行许可另由控制行锁内校验。 */
  public AutoCloseable attach(IdentityProof worker, Partition partition, BooleanSupplier live) {
    var key = new Session(worker, partition);
    require(live.getAsBoolean() && writers.putIfAbsent(key, live) == null, "WORKER_SESSION_CONFLICT");
    return () -> writers.remove(key, live);
  }

  @Override public void access(IdentityProof worker, Partition partition) {
    var live = writers.get(new Session(worker, partition));
    require(live != null && live.getAsBoolean(), "WORKER_SESSION_DENIED");
  }
}
