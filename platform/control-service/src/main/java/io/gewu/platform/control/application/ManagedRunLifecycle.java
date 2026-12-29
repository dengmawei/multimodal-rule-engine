package io.gewu.platform.control.application;

import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.contracts.RuntimeCommit.Partition;
import io.gewu.platform.control.domain.TransferChecks;
import io.gewu.platform.control.domain.TransferChecks.*;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.plan.OperatorPlanAdmission;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.util.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 受管运行的命令入口。宿主在事务外完成包服务准入、停领、查原批与被动恢复。
 * 事务内只读权威本地材料，不持锁调用远端。命令未知按相同身份查证，不能自行恢复旧许可。
 */
public final class ManagedRunLifecycle {
  public interface AuthoritySource {
    /** 认证主体由宿主提供。拒绝越权请求时不可暴露原命令是否存在。 */
    void authorize(Identity actor, Command command);

    /** 只允许取回与命令和控制修订绑定的服务端证明，包含源端停稳及目标恢复预留。 */
    Evidence evidence(Command command, State state);

    /** 放行前复核授权、预留租约、精确包和冻结头仍然有效，包括授权失效后的在途请求。 */
    void verify(Command command, Evidence evidence);

    /** 复核当前会话仍有该分区的相应权限，外发还须通过独立的交付日志授权。 */
    void access(IdentityProof worker, Partition partition);
  }

  public record Evidence(OperatorPlanAdmission.Compiled compiled, PackageDigest sdk, CodecRef codec,
                         List<Branch> calendars, Reservation reservation, Map<Slot, Cut> cuts,
                         Map<Slot, Image> restored, long restoreBytes) {
    public Evidence {
      calendars = List.copyOf(calendars);
      cuts = Map.copyOf(cuts);
      restored = Map.copyOf(restored);
    }
  }

  private final RunTransferMapper mapper;
  private final TransactionTemplate tx;
  private final TransactionTemplate registration;
  private final AuthoritySource source;

  public ManagedRunLifecycle(RunTransferMapper mapper, TransactionTemplate tx, AuthoritySource source) {
    this.mapper = Objects.requireNonNull(mapper);
    this.tx = Objects.requireNonNull(tx);
    this.registration = new TransactionTemplate(Objects.requireNonNull(tx.getTransactionManager()), tx);
    registration.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.source = Objects.requireNonNull(source);
  }

  public Optional<Decision> lookup(Identity actor, Command cmd) {
    source.authorize(actor, cmd);

    var body = mapper.decision(cmd.scope(), cmd.request().value());
    if (body == null) return Optional.empty();
    var decision = read(body.getBytes(UTF_8), Decision.class);
    require(actor.equals(decision.actor()) && cmd.equals(decision.command()), "COMMAND_CONFLICT");
    return Optional.of(decision);
  }

  public Decision execute(Identity actor, Command cmd) {
    return execute(actor, cmd, null);
  }

  /** 仅首次成功的 START 能登记空账起点。读回旧决定不会重新创建会话见证。 */
  Decision execute(Identity actor, Command cmd, AlarmDeliveryLedger alarm) {
    source.authorize(actor, cmd);

    return tx.execute(status -> {
      var scope = cmd.scope();
      mapper.ensure(scope, write(State.empty()));
      var state = lock(scope);
      var original = lookup(actor, cmd);
      if (original.isPresent()) return original.get();

      Decision decision;
      String activated = null;
      try {
        TransferChecks.command(state, cmd);
        if (cmd.operation() == REVOKE) {
          // 紧急撤权不依赖失联 Worker、包目录或恢复材料可用，不推断告警已经结束。
          decision = TransferChecks.decide(actor, state, cmd, null);
        } else {
          require(!mapper.pending(scope), "QUERY_ORIGINAL_COMMIT");
          if (cmd.operation() != MOVE)
            require(!mapper.used(scope, cmd.version().value()), "VERSION_ALREADY_USED");

          var proof = source.evidence(cmd, state);
          var plan = Plan.freeze(scope, cmd.version(), proof.compiled(), proof.sdk(),
              proof.codec(), proof.calendars());
          var prepared = new Prepared(plan, proof.reservation(), proof.cuts(),
              proof.restored(), proof.restoreBytes());
          decision = TransferChecks.decide(actor, state, cmd, prepared);
          source.verify(cmd, proof);
          if (cmd.operation() != MOVE) activated = cmd.version().value();
        }
      } catch (Refused failure) {
        decision = new Decision(actor, cmd, failure.getMessage(), state, List.of());
      } catch (PointContractException failure) {
        decision = new Decision(actor, cmd, failure.code() + failure.pointer(), state, List.of());
      } catch (OperatorPlanAdmission.Rejected failure) {
        decision = new Decision(actor, cmd, failure.getMessage() + failure.pointer(), state, List.of());
      }

      source.authorize(actor, cmd);
      if (decision.state().revision() != state.revision())
        require(mapper.replace(scope, write(decision.state())) == 1, "CONTROL_REVISION_CHANGED");
      mapper.record(scope, cmd.request().value(), activated, write(decision));
      if (alarm != null && cmd.operation() == START && "START".equals(decision.result())) alarm.created(decision);
      return decision;
    });
  }

  private State lock(Scope scope) {
    var body = mapper.lock(scope);
    if (body == null) throw new SecurityException("RUN_SCOPE_DENIED");
    return read(body.getBytes(UTF_8), State.class);
  }

  /**
   * 在控制行锁内登记本地提交意向或领取记录。调用方必须在同一事务持久保管原尝试，
   * 交接前停领并排除或查清在途项。返回后不能将曾经通过的检查当作外部写许可。
   */
  public void reserve(Scope scope, IdentityProof worker, Authority authority, Runnable recordAttempt) {
    reserve(tx, scope, worker, authority, recordAttempt);
  }

  /**
   * 仅计算意向登记使用读已提交。空分区在可重复读下锁定的索引间隙可能跨运行重叠，
   * 两个首次登记会互相阻塞插入。仍先锁定所属运行，逐笔核权和锁定已有前驱，
   * 由同一事务写入唯一帧及告警候选。若已有外层事务则沿用它，不拆分提交。
   */
  void registerAttempt(Scope scope, IdentityProof worker, Authority authority, Runnable recordAttempt) {
    reserve(registration, scope, worker, authority, recordAttempt);
  }

  private void reserve(TransactionTemplate transaction, Scope scope, IdentityProof worker,
                       Authority authority, Runnable recordAttempt) {
    transaction.executeWithoutResult(status -> {
      checkLocked(scope, worker, authority);
      recordAttempt.run();
    });
  }

  /** 供固定会话在恢复和外发边界重新核权。只检查当前运行，不登记新意向或签发独立交付写权。 */
  public void requireCurrent(Scope scope, IdentityProof worker, Authority authority) {
    tx.executeWithoutResult(status -> checkLocked(scope, worker, authority));
  }

  /** 读取本地分区前缀时也必须先锁运行行，避免读取期间发生搬移。 */
  <T> T withCurrent(Scope scope, IdentityProof worker, Authority authority, java.util.function.Supplier<T> read) {
    return tx.execute(status -> {
      checkLocked(scope, worker, authority);
      return read.get();
    });
  }

  private void checkLocked(Scope scope, IdentityProof worker, Authority authority) {
    var state = lock(scope);
    var partition = authority.head().partition();
    var slot = new Slot(partition.stageId(), partition.partitionId());
    require(state.plan() != null && !state.interrupted()
        && slot.at(scope, state.plan().version()).equals(partition), "FENCED_WRITER");
    var grant = state.grants().stream().filter(g -> g.slot().equals(slot)).findFirst()
        .orElseThrow(() -> new Refused("FENCED_WRITER"));
    require(worker.equals(grant.worker()) && grant.epoch() == authority.ownerEpoch()
        && grant.permit().equals(authority.permitId())
        && state.plan().codec().equals(authority.stateFormat()), "FENCED_WRITER");
    require(authority.unresolved() == null, "QUERY_ORIGINAL_COMMIT");

    source.access(worker, partition);
    var positions = new HashMap<String, Long>();
    authority.nextPositions().forEach((channel, position) -> positions.put(channel.value(), position));
    grant.requireFrontier(authority.head(), positions);
  }
}
