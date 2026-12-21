package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.persistence.PointRuleMapper;
import io.gewu.platform.control.persistence.PointRuleMapper.Ticket;
import io.gewu.platform.plan.WorkerPreparation;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/** 远端保护先于生效。MySQL 的规则行串行化控制决定与分区追加，响应丢失只读原命令。 */
public final class PointLifecycle {
  record Cleanup(Scope scope, Material material) {}
  record Request(Scope scope, Intent intent) {}
  public record Receipt(Intent intent, String phase, String reason, String instance, String revision,
                        String effectiveOperation) {}

  private final PointRuleMapper db;
  private final TransactionTemplate tx;
  private final PointProtection protection;
  private final PointSessions sessions;
  private final String space;

  public PointLifecycle(PointRuleMapper db, TransactionTemplate tx, PointProtection protection,
                        PointSessions sessions, String space) {
    this.db = db;
    this.tx = tx;
    this.protection = protection;
    this.sessions = sessions;
    this.space = space;
  }

  private Actor authorize(String bearer, String requested) {
    if (!space.equals(requested)) throw new RunStartException("SCOPE_DENIED", 403);
    return protection.authorize(bearer, space);
  }

  static State decode(String body, Scope scope) {
    if (body == null) throw new RunStartException("POINT_RUN_NOT_FOUND", 404);
    var state = ControlJson.read(body.getBytes(UTF_8), State.class);
    if (!scope.equals(state.scope())) throw new RunStartException("SCOPE_DENIED", 403);
    return state;
  }

  private State state(Scope scope, String graph) {
    var body = db.state(space, graph);
    return body == null ? new State(scope, graph, 0, null, null, Status.IDLE, null, 0, null, null)
        : decode(body, scope);
  }

  public Map<String,Object> versions(String bearer, String requested, String graph) {
    var actor = authorize(bearer, requested);
    var state = state(Scope.of(actor), graph);
    var result = new LinkedHashMap<String,Object>();
    result.put("graphId", graph);
    result.put("controlRevision", Long.toString(state.revision()));
    result.put("published", summary(bearer, state.scope(), state.published()));
    result.put("run", summary(bearer, state.scope(), state.run()));
    result.put("instance", state.status());
    result.put("reason", state.reason());
    result.put("ownerEpoch", Long.toString(state.epoch()));
    result.put("actions", state.actions());
    return result;
  }

  private Object summary(String bearer, Scope scope, Material material) {
    if (material == null) return null;
    var drift = protection.drift(bearer, scope, material);
    var run = PointProtection.run(scope, material.owner(), material.graph(), material.frozen(), material.snapshot(space));
    var release = run.running();
    return Map.of("groupId", release.snapshot().ref().groupId().value(), "id", material.owner(), "version", material.version(),
        "graphRevision", material.revision(),
        "planFingerprint", material.fingerprint(), "snapshotRevision", release.snapshot().ref().revision().value(),
        "members", release.snapshot().members().stream().map(id -> id.value()).toList(),
        "targets", release.targets().stream().map(t -> t.targetId().value() + " R" + t.bindingVersion().value()).toList(),
        "changes", drift == null ? List.of() : List.of(drift));
  }

  public Receipt query(String bearer, String requested, String requestId, String operation, String graph) {
    var actor = authorize(bearer, requested);
    var ticket = db.ticket(space, requestId);
    if (ticket == null) throw new RunStartException("POINT_COMMAND_NOT_FOUND", 404);
    var request = ControlJson.read(ticket.intentBody().getBytes(UTF_8), Request.class);
    if (!Objects.equals(operation, request.intent().operationId()) || !Objects.equals(graph, request.intent().graphId())) {
      throw new RunStartException("POINT_COMMAND_NOT_FOUND", 404);
    }
    return replay(actor, ticket, request.intent());
  }

  private Receipt replay(Actor actor, Ticket ticket, Intent intent) {
    if (!actor.actorId().equals(ticket.actorId())) throw new RunStartException("SCOPE_DENIED", 403);
    if (!ticket.intentBody().equals(ControlJson.write(new Request(Scope.of(actor), intent)))) {
      throw new RunStartException("COMMAND_ID_CONFLICT", 409);
    }
    return ticket.resultBody() == null ? new Receipt(intent, "PENDING", null, null, null, null)
        : ControlJson.read(ticket.resultBody().getBytes(UTF_8), Receipt.class);
  }

  public Receipt submit(String bearer, String requested, Intent intent) {
    var actor = authorize(bearer, requested);
    var scope = Scope.of(actor);
    var prior = db.ticket(space, intent.requestId());
    if (prior != null) return replay(actor, prior, intent);

    var before = intent.graphId() != null ? state(scope, intent.graphId())
        : decode(db.byOperation(space, intent.operationId()), scope);
    Material acquired = null;
    String rejection = null;
    try {
      before.require(intent);
      acquired = switch (intent.action()) {
        case PUBLISH -> protection.publish(bearer, actor, intent);
        case START -> before.published().forRun(actor.actorId());
        default -> null;
      };
    } catch (RunStartException refused) {
      rejection = refused.code();
    }

    var ticket = new Ticket(space, intent.requestId(), actor.actorId(),
        ControlJson.write(new Request(scope, intent)), null, cleanup(scope, acquired));
    try {
      db.reserve(ticket);
    } catch (DuplicateKeyException race) {
      return replay(actor, db.ticket(space, intent.requestId()), intent);
    }
    if (rejection != null) return reject(ticket, intent, rejection);

    State next;
    try {
      if (acquired != null) protection.acquire(bearer, scope, acquired);
      WorkerPreparation.IdentityProof host = null;
      if (acquired != null || intent.action() == Action.RESUME) {
        var check = intent.action() == Action.PUBLISH ? PointProtection.Check.PUBLISH : PointProtection.Check.START;
        host = protection.check(bearer, actor, acquired == null ? before.run() : acquired, check);
      }
      next = before.transition(intent, acquired, host);
      if (before.revision() == 0) db.ensure(space, before.graph(), ControlJson.write(before));

      var refreshed = authorize(bearer, requested);
      if (!scope.equals(Scope.of(refreshed)) || !actor.actorId().equals(refreshed.actorId())) {
        throw new RunStartException("SCOPE_DENIED", 403);
      }
      apply(ticket, intent, before, next, refreshed);
    } catch (RunStartException failure) {
      return reject(ticket, intent, failure.code());
    } catch (RuntimeException uncertain) {
      // 即使提交响应丢失，条件结算也不能把已生效命令改判为失败或释放其保护。
      var frames = uncertain.getStackTrace();
      LoggerFactory.getLogger(getClass()).warn("均温命令未完成 {} {}", uncertain.getClass().getSimpleName(),
          frames.length == 0 ? "" : frames[0]);
      return reject(ticket, intent, "POINT_PREPARATION_FAILED");
    }

    sessions.changed(next, intent.action(), bearer);
    return replay(actor, db.ticket(space, intent.requestId()), intent);
  }

  private void apply(Ticket ticket, Intent intent, State before, State next, Actor actor) {
    var retired = switch (intent.action()) {
      case STOP -> before.run();
      case PUBLISH -> before.published();
      default -> null;
    };
    var receipt = new Receipt(intent, "CONFIRMED", null, next.status().name(),
        Long.toString(next.revision()), next.operation());
    tx.executeWithoutResult(status -> {
      if (db.lock(space, before.graph()) != before.revision()) throw conflict();
      if (actor.validUntilMillis() <= System.currentTimeMillis()) throw new RunStartException("SCOPE_DENIED", 403);
      if (intent.action() == Action.START || intent.action() == Action.RESUME) sessions.grant(next);

      if (db.update(space, next.graph(), next.operation(), next.revision(), ControlJson.write(next)) != 1
          || db.finish(space, ticket.requestId(), ControlJson.write(receipt), cleanup(next.scope(), retired)) != 1) {
        throw conflict();
      }
    });
  }

  private static String cleanup(Scope scope, Material material) {
    return material == null ? null : ControlJson.write(new Cleanup(scope, material));
  }

  private Receipt reject(Ticket ticket, Intent intent, String reason) {
    var receipt = new Receipt(intent, "REJECTED", reason, null, null, null);
    if (db.finish(ticket.spaceId(), ticket.requestId(), ControlJson.write(receipt), ticket.releaseBody()) == 1) {
      return receipt;
    }
    return ControlJson.read(db.ticket(ticket.spaceId(), ticket.requestId()).resultBody().getBytes(UTF_8), Receipt.class);
  }

  /** 未生效的过期准备不能再提交。关闭按持有者幂等，失联保留待释放项。 */
  public void settle() {
    for (var ticket : db.abandoned()) {
      var request = ControlJson.read(ticket.intentBody().getBytes(UTF_8), Request.class);
      reject(ticket, request.intent(), "PREPARATION_EXPIRED");
    }
    for (var ticket : db.due()) {
      try {
        var cleanup = ControlJson.read(ticket.releaseBody().getBytes(UTF_8), Cleanup.class);
        protection.release(cleanup.scope(), cleanup.material());
        db.cleaned(ticket.spaceId(), ticket.requestId());
      } catch (RuntimeException retry) {
        LoggerFactory.getLogger(getClass()).warn("均温引用尚未释放 {}", retry.getClass().getSimpleName());
      }
    }
  }
}
