package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InitialRunAuthority.Assignment;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.StageReplica;
import io.gewu.platform.control.domain.StrictAsync.Limits;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.StrictAsyncWork;
import io.gewu.platform.plan.StrictAsyncWork.Outcome;
import io.gewu.platform.plan.StrictAsyncWork.StartFrame;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 实库核对尝试与结果责任。阶段准备和进程故障由应用联验另行覆盖。 */
class StrictUnitHandoffExternalIT {
  @Test @Timeout(120)
  void frozenAttemptRetainsItsIdentityAndNewOwnerCanUseTheProtectedResult() throws Exception {
    var configuration = Path.of(System.getProperty("t02.connections"));
    try (var database = ControlPersistence.dataSource(TimeInputExternalIT.configuration(configuration))) {
      for (String ddl : List.of("V032__task_strict_async_operation.sql", "V033__task_strict_async_timer.sql",
          "V036__task_debug_business_clock.sql")) {
        TimeInputExternalIT.applyMigration(database, ddl);
      }
      try (var session = ControlPersistence.sessions(database).openSession(false)) {
        var runs = mock(RunStartMapper.class);
        var sql = session.getMapper(StrictAsyncMapper.class);
        var runtime = new MyBatisStrictAsync(runs, sql, session.getMapper(StrictAsyncTimerMapper.class),
            new Limits(16, 10_000, 500, 3), null, null);
        String digest = SampleRound.hash("fixed-fixture-plan");
        String suffix = UUID.randomUUID().toString();
        var row = new Row("op-" + suffix, "tenant", "organization", "scope", "operator", "service", "request",
            "task", "graph", "1", digest, "run", "scope-" + suffix, Phase.PREPARED, digest, digest, digest, null);
        var gate = new Gate(row.operationId(), row.runId(), row.runScope(), "start", "original",
            "worker-a", "session-a", digest, Gate.RUNNING, 1);
        var original = owner(row, "worker-a", "session-a", "first-replica", 1, Assignment.ARMED);
        when(runs.gate(row)).thenReturn(gate);
        when(runs.unitAssignment(row, "device")).thenReturn(original);
        when(runs.worker(row)).thenReturn(new WorkerCommand(row.operationId(), gate.commandId(), gate.workerId(),
            gate.sessionId(), digest, digest, WorkerPreparation.Receipt.OPERATORS_PREPARED, null, null));
        var clock = new AtomicLong(1_000);
        when(runs.sampleCommitMillis()).thenAnswer(call -> clock.get());
        String input = new AppendEventJsonCodec().encode(new EventRecord(new Identity("event"),
            new OutputRecord("measurement", new TextValue("D42"), new TimestampValue(0, 0), new ObjectValue(Map.of()),
                new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append()), Map.of()));
        String cause = StrictAsyncWork.requestId(row.runScope(), "stage", "device", "node", "input", 1);
        var start = new StartFrame(row.runScope(), "stage", "device", digest, "node", cause, "input", 1, 1,
            SampleRound.hash(""), input, 1_000, 11_000, 3, "device-area", "{}", "{}", Map.of(), digest, List.of());
        var write = new HashMap<String, Object>(Map.of("operation", row.operationId(), "delivery", "input",
            "stage", "stage", "unit", "device", "sequence", 1, "event", input, "now", 1_000, "deadline", 11_000,
            "maxAttempts", 3, "initialPhase", "ADMITTED"));
        assertEquals(1, sql.admit(write));
        write.putAll(Map.of("start", WorkerPreparationCodec.write(start), "digest", start.digest().substring(7), "request", cause));
        assertEquals(1, sql.start(write));
        runtime.next(row, "input");
        var old = runtime.next(row, "input").attempt();
        assertNotNull(old);
        var originalBasis = runtime.migrationBasis(row, original);
        assertEquals(1, originalBasis.confirmedStateSeq());

        var frozen = owner(row, "worker-a", "session-a", "first-replica", 1, Assignment.REVOKED);
        when(runs.unitAssignment(row, "device")).thenReturn(frozen);
        assertEquals(originalBasis, runtime.migrationBasis(row, frozen));
        assertNull(runtime.next(row, "input").attempt());
        var oldReply = new Outcome(cause, old.attemptId(), "session-a", old.target().branchId(), 1, "SUCCESS", "{}");
        assertEquals("STRICT_ASYNC_OWNER_STALE", assertThrows(RunStartException.class,
            () -> runtime.receive(row, old, oldReply)).code());

        readyReplica(runs, row, "worker-b", "session-b", "second-replica", "secondary-command", digest, 2);
        assertEquals("IN_FLIGHT", runtime.next(row, "input").view().phase(), "旧尝试租约仍须等待原截止时间");
        clock.set(1_600);
        assertEquals("READY", runtime.next(row, "input").view().phase());
        var replacement = runtime.next(row, "input");
        var sent = replacement.attempt();
        assertNotNull(sent);
        assertEquals("worker-b", replacement.workerId());
        assertEquals("session-b", sent.target().sessionId());
        assertEquals(cause, sent.frame().requestId());
        assertNotEquals(old.attemptId(), sent.attemptId());
        var protectedReply = new Outcome(cause, sent.attemptId(), "session-b", sent.target().branchId(), 2, "SUCCESS", "{}");
        runtime.receive(row, sent, protectedReply);
        assertEquals("RECEIVED", runtime.next(row, "input").view().phase());

        // 后继代次读取已持久化的执行结果，无须获得旧 Worker 的内存或再次发起外部调用。
        readyReplica(runs, row, "worker-c", "session-c", "third-replica", "third-command", digest, 3);
        var completion = runtime.next(row, "input");
        assertNull(completion.attempt());
        assertNotNull(completion.complete());
        assertEquals("worker-c", completion.workerId());
        assertEquals("session-c", completion.complete().target().sessionId());
        assertEquals(cause, completion.complete().frame().requestId());
        assertEquals(protectedReply, completion.complete().resultFrame().original());
      }
    }
  }

  private static Assignment owner(Row row, String worker, String session, String replica, long epoch, String state) {
    return new Assignment(row.operationId(), "stage", "device", replica, worker, session, "permit-" + epoch,
        epoch, epoch, "branch-" + epoch, state);
  }

  private static void readyReplica(RunStartMapper runs, Row row, String worker, String session, String replica,
      String command, String digest, long epoch) {
    var owner = owner(row, worker, session, replica, epoch, Assignment.ARMED);
    when(runs.unitAssignment(row, "device")).thenReturn(owner);
    when(runs.stageReplicaById(row, replica)).thenReturn(new StageReplica(row.operationId(), "placement-" + epoch, "stage",
        replica, worker, session, digest, command, digest, digest, StageReplica.State.READY));
  }
}
