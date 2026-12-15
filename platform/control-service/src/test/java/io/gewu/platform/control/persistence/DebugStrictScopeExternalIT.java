package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.*;
import io.gewu.platform.control.domain.InitialRunAuthority.*;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.StrictAsyncWork.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 在独立 InnoDB 事务验证调试钟、R 后释放和代次撤权。当前运行归属由固定测试授权提供。 */
class DebugStrictScopeExternalIT {
  @ParameterizedTest @ValueSource(strings={"SUCCESS","CANCELLED","TIMEOUT","EXPIRED"})
  void durableClockAndResponseObeyOriginalAttempt(String terminal) throws Exception {
    var connections=Path.of(System.getProperty("t02.connections"));
    try (var db=ControlPersistence.dataSource(TimeInputExternalIT.configuration(connections))) {
      // 首次 TCP 握手偶发超时。只在尚未执行任何 SQL 时重试一次；下面的迁移与业务断言仍只执行一次。
      try (var ready=db.getConnection()) { assertEquals("gewu_it",ready.getCatalog()); }
      catch (java.sql.SQLTransientConnectionException handshake) {
        System.out.println("调试实库首次握手超时，重新连接后检查库名");
        try (var ready=db.getConnection()) { assertEquals("gewu_it",ready.getCatalog()); }
      }
      for (var ddl:List.of("V032__task_strict_async_operation.sql","V033__task_strict_async_timer.sql",
          "V035__control_debug_session_binding.sql","V036__task_debug_business_clock.sql"))
        TimeInputExternalIT.applyMigration(db,ddl);
      try (var session=ControlPersistence.sessions(db).openSession(false)) {
        var sql=session.getMapper(StrictAsyncMapper.class);
        var timers=session.getMapper(StrictAsyncTimerMapper.class);
        var runs=mock(RunStartMapper.class);
        var runtime=new MyBatisStrictAsync(runs,sql,timers,new StrictAsync.Limits(16,1000,500,2),null,null);
        String id=UUID.randomUUID().toString(), digest=SampleRound.hash("plan");
        String request="dbg-"+id, op="op-"+id, scope="scope-"+id;
        var row=new Row(op,"t","o","s","user","service",request,"dbg-"+UUID.randomUUID(),"graph","1",digest,"run",scope,
            Phase.PREPARED,digest,digest,null,null);
        var event=new EventRecordJsonCodec().encode(new EventRecord(new Identity("same-event"),
            new OutputRecord("measurement",new TextValue("D1"),new TimestampValue(0,0),new ObjectValue(Map.of()),
                new Quality(Set.of("GOOD"),null,List.of()),new RecordChange.Append()),Map.of()));
        long destination=terminal.equals("TIMEOUT") ? 1000 : 50;
        var fixture=new DebugFixture(List.of("P"),0,1000,0L,List.of(
            new DebugFixture.Step("data",DebugFixture.Kind.DATA,"P",event,null,null,null),
            new DebugFixture.Step("advance",DebugFixture.Kind.ADVANCE_PROCESSING_TIME,null,null,destination,"data",null),
            new DebugFixture.Step("response",DebugFixture.Kind.RELEASE_MOCK_RESPONSE,null,null,null,"data","测试区域")),
            List.of(),5);
        assertThrows(RunStartException.class,()->DebugStrictScope.bind(sql,row,fixture));
        var sessions=session.getMapper(DebugSessionMapper.class);
        sessions.create(new DebugSessionMapper.Session(id,"t","o","s","user",
            request,row.taskId(),fixture.digest().value(),"{}",WorkerPreparationCodec.write(fixture),"{}",null,false));
        var runRows=session.getMapper(RunStartMapper.class);
        assertNull(runRows.debugExpired(request));
        if (!terminal.equals("EXPIRED")) {
          sessions.deadline(id,request,60_000);
          when(runs.debugExpired(request)).thenAnswer(unused->runRows.debugExpired(request));
        } else when(runs.debugExpired(request)).thenReturn(false);
        DebugStrictScope.bind(sql,row,fixture);

        when(runs.gate(row)).thenReturn(new Gate(op,"run",scope,"decision","cmd","worker","session",digest,Gate.RUNNING,1));
        when(runs.worker(row)).thenReturn(new WorkerCommand(op,"cmd","worker","session",digest,digest,
            WorkerPreparation.Receipt.OPERATORS_PREPARED,null,null));
        var unitOwner = new Assignment(op,"stage","unit","replica","worker","session","permit",1,1,"branch",Assignment.ARMED);
        when(runs.assignments(row)).thenReturn(List.of(unitOwner));
        when(runs.unitAssignment(row, "unit")).thenReturn(unitOwner);
        var fields=new HashMap<String,Object>(Map.of("operation",op,"delivery","data","unit","unit","stage","stage",
            "sequence",1,"event",event,"now",0,"deadline",1000,"maxAttempts",2,"initialPhase","ADMITTED"));
        assertEquals(1,sql.admit(fields));
        assertEquals("DEBUG_CLOCK_FRONTIER_PENDING",assertThrows(RunStartException.class,
            ()->runtime.advanceClock(row,"advance")).code());
        String cause=StrictAsyncWork.requestId(scope,"stage","unit","node","data",1);
        var frame=new StartFrame(scope,"stage","unit",digest,"node",cause,"data",1,1,SampleRound.hash(""),
            event,0,1000,2,"device-area","{}","{}",Map.of(),digest,List.of(),fixture.digest().value());
        fields.putAll(Map.of("request",cause,"start",WorkerPreparationCodec.write(frame),"digest",frame.digest().substring(7)));
        assertEquals(1,sql.start(fields));
        assertThrows(RunStartException.class,()->runtime.advanceClock(row,"advance"));
        assertThrows(RunStartException.class,()->runtime.releaseMock(row,"response"));

        runtime.next(row,"data");
        assertNull(runtime.next(row,"data").attempt());
        assertNull(runtime.next(row,"data").attempt());
        assertEquals("IN_FLIGHT",runtime.read(row,"data").phase());
        assertEquals(destination,runtime.advanceClock(row,"advance"));
        assertEquals(destination,runtime.advanceClock(row,"advance"));
        session.clearCache();
        assertEquals(destination,DebugStrictScope.load(sql,row).state.clockMillis());
        if (terminal.equals("TIMEOUT")) {
          assertThrows(RunStartException.class,()->runtime.releaseMock(row,"response"));
          assertEquals("TIMEOUT",runtime.next(row,"data").view().outcome());
        } else {
          runtime.releaseMock(row,"response");
          runtime.releaseMock(row,"response");
          var attempt=runtime.next(row,"data").attempt();
          assertEquals("测试区域",attempt.debugRead().area());
          var response=new Outcome(cause,attempt.attemptId(),"session","branch",1,"SUCCESS","{}");
          if (terminal.equals("CANCELLED") || terminal.equals("EXPIRED")) {
            if (terminal.equals("CANCELLED")) runtime.cancelDebug(row);
            else {
              sessions.deadline(id,request,-1);
              when(runs.debugExpired(request)).thenAnswer(unused->runRows.debugExpired(request));
              assertTrue(runRows.debugExpired(request));
            }
            assertThrows(RunStartException.class,()->runtime.receive(row,attempt,response));
            assertEquals("CANCELLED",runtime.next(row,"data").view().outcome());
            assertThrows(RunStartException.class,()->runtime.releaseMock(row,"response"));
          } else assertEquals("RESULT_COMMITTED",runtime.receive(row,attempt,response).phase());
        }
        session.clearCache();
        assertEquals("RECEIVED",runtime.next(row,"data").view().phase());
        var completion=runtime.next(row,"data").complete();
        assertEquals(terminal.equals("EXPIRED") ? "CANCELLED" : terminal,completion.outcome().status());
        assertEquals(destination,completion.resultFrame().observedMillis());
        verify(runs,never()).sampleCommitMillis();
        session.rollback();
      }
    }
  }
}
