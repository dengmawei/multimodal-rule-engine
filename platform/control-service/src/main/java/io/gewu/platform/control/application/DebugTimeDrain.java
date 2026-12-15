package io.gewu.platform.control.application;

import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.persistence.DebugSessionMapper;
import io.gewu.platform.control.persistence.DebugSessionMapper.Session;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** 分开推进来源、计算/R 与平台捕获；单次命令有帧预算，同一会话下次从控制库接续。 */
final class DebugTimeDrain {
  private final DebugSessionMapper db;
  private final RunStartCoordinator runs;
  private final RunStartStore store;

  DebugTimeDrain(DebugSessionMapper db,RunStartCoordinator runs,RunStartStore store) {
    this.db = db;
    this.runs = runs;
    this.store = store;
  }

  enum Drain { SETTLED, FRAME_BUDGET, DEPENDENCY }
  record Closure(Row run, String waitingFor) {}

  /** 已结算的全部 END 由原有限运行完成目标 END 的结算。中途取消只封口已经接管的前缀。 */
  Closure cancelSettled(Actor actor, Row run, boolean bounded) {
    try {
      if (bounded) {
        var input = store.readTimeInput(actor,run);
        if (!input.lanes().isEmpty() && input.ended()) return new Closure(runs.finishTime(actor,run),null);
      }
      return new Closure(runs.cancelSettledDebug(actor,run),null);
    } catch (RunStartException pending) {
      if (!Set.of("DEBUG_EXCHANGE_SETTLEMENT_REQUIRED","DEBUG_TIME_PROGRESS_PENDING","TIME_INPUT_SETTLEMENT_REQUIRED",
          "TIME_EXECUTION_FINALIZATION_PENDING","TIME_EXECUTION_CAPTURE_PENDING",
          "TIME_EXECUTION_RECOVERY_CONFIRMATION_REQUIRED").contains(pending.code())) throw pending;
      // 正式门仍持有责任时将等待原因写入可重试的取消回执。缺证、权限错误继续从原入口报告。
      return new Closure(run,pending.code());
    }
  }

  private static boolean captureDeferred(RunStartException cause) {
    return Set.of("TIME_EXECUTION_PROGRESS_DEPENDENCY_PENDING","TIME_EXECUTION_CAPTURE_PREDECESSOR_PENDING").contains(cause.code());
  }

  /** 单一工作槽只保护提交到 R。R 后受依赖限制的效果仍有权威帧，可由确认前沿重新发现。 */
  Drain drain(Actor actor, Session session, Row run) {
    for (int round = 0; round < 8; round++) {
      var pending = db.pending(session.sessionId());
      TimeExecution.Confirmation proof;
      if (pending == null) {
        var next = runs.advanceTime(actor,run);
        if ("WAITING".equals(next.state())) {
          var captures = drainCaptures(actor,session,run);
          if (captures != Drain.SETTLED) return captures;
          return store.readTimeInput(actor,run).lanes().stream().allMatch(lane -> lane.admitted()==lane.settled())
              ? Drain.SETTLED : Drain.DEPENDENCY;
        }
        if (next.receipt() == null) continue;
        proof = new TimeExecution.Confirmation(next.binding(), next.receipt().frame());
        db.confirm(session.sessionId(), WorkerPreparationCodec.write(proof));
      } else proof = WorkerPreparationCodec.read(pending.getBytes(StandardCharsets.UTF_8), TimeExecution.Confirmation.class);

      store.confirmTimeFrame(actor, run, proof.binding(), proof.frame());
      try {
        store.captureTimeFrame(actor, run, proof);
      } catch (RunStartException dependency) {
        if (!captureDeferred(dependency)) throw dependency;
        // 先留查询标记再让出工作槽。崩溃后重试同一效果沿用原捕获的去重与发布门。
        db.capturePending(session.sessionId());
      }
      db.confirm(session.sessionId(), null);
    }
    return Drain.FRAME_BUDGET;
  }

  private Drain drainCaptures(Actor actor, Session session, Row run) {
    if (db.receipt(session.sessionId(),"@capture")==null) return Drain.SETTLED;
    int applied = 0;
    var blocked = new HashSet<ExecutionRound.Binding>();
    for (var proof : store.pendingDebugCaptures(actor,run)) {
      if (blocked.contains(proof.binding())) continue;
      try {
        store.captureTimeFrame(actor,run,proof);
        if (++applied >= 16) return Drain.FRAME_BUDGET;
      } catch (RunStartException dependency) {
        if (!captureDeferred(dependency)) throw dependency;
        blocked.add(proof.binding());
      }
    }
    if (!blocked.isEmpty()) return Drain.DEPENDENCY;
    db.captureDrained(session.sessionId());
    return Drain.SETTLED;
  }

}
