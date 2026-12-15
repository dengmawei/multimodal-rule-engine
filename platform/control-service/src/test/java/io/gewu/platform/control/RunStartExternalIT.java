package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.control.application.RunAuditProjector;
import io.gewu.platform.control.application.RunAuditProjector.Event;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.client.HttpRunAuditTarget;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.persistence.MyBatisRunStartStore;
import io.gewu.platform.control.persistence.MyBatisRunAuditProjection;
import io.gewu.platform.control.persistence.RunStartMapper;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Identity;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class RunStartExternalIT {
  @Test void acceptedRequestAndAuditSurviveStoreRestartWithOneActiveRunPerTask(@TempDir Path auditWorkspace) throws Exception {
    var settings = new Properties();
    try (var input = Files.newBufferedReader(Path.of(System.getProperty("t02.connections")))) {
      settings.load(input);
    }
    assertTrue(settings.getProperty("jdbc.url").matches("jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"));
    try (var dataSource = ControlPersistence.dataSource(settings)) {
      try (var connection = dataSource.getConnection()) {
        assertEquals("gewu_it",connection.getCatalog());
        var runner = new ScriptRunner(connection);
        runner.setLogWriter(null);
        runner.setErrorLogWriter(null);
        runner.setStopOnError(true);
        for (String file : java.util.List.of("V001__task_run_start.sql","V002__task_run_scope_history.sql",
            "V003__task_worker_preparation.sql","V004__task_initial_unit_authority.sql",
            "V005__task_sample_source.sql","V006__task_sample_ingress_inbox.sql","V007__task_sample_execution.sql",
            "V008__task_sample_termination.sql","V009__task_sample_key_state.sql","V010__task_sample_worker_recovery.sql",
            "V011__task_sample_pause.sql","V012__task_sample_stop_checkpoint.sql","V013__task_sample_resume_claim.sql",
            "V014__task_sample_delivery.sql","V015__task_sample_recovery_candidate.sql",
            "V016__task_run_audit_projection.sql")) {
          if (file.startsWith("V007")) {
            try (var applied = connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_termination",null)) {
              if (applied.next()) continue;
            }
          }
          if (file.startsWith("V008")) {
            try (var applied = connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_recovery",null)) {
              if (applied.next()) continue;
            }
          }
          if (file.startsWith("V010")) {
            try (var applied=connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_pause",null)) {
              if (applied.next()) continue;
            }
          }
          if (file.startsWith("V016")) {
            try (var applied=connection.getMetaData().getColumns(connection.getCatalog(),null,"task_run_start_audit",
                "projection_retry_after")) {
              if (applied.next()) continue;
            }
          }
          try (var migration = new java.io.InputStreamReader(getClass().getResourceAsStream("/db/migration/" + file),StandardCharsets.UTF_8)) {
            runner.runScript(migration);
          }
        }
      }
      var mapper = new SqlSessionTemplate(ControlPersistence.sessions(dataSource)).getMapper(RunStartMapper.class);
      var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
      var original = new MyBatisRunStartStore(mapper,tx,Clock.systemUTC());
      var space = "control-test-" + UUID.randomUUID();
      var actor = new Actor("tenant-test","org-test",space,"operator","control-service",Long.MAX_VALUE);
      var command = new Command("start-a","task-a","graph-a","2",PackageDigest.ofBytes(new byte[]{4}).value());
      var accepted = original.accept(actor,command);
      assertEquals(Phase.ACCEPTED,accepted.phase());
      var restarted = new MyBatisRunStartStore(mapper,tx,Clock.systemUTC());
      assertEquals(accepted,restarted.find(actor,command.requestId()));
      assertEquals(accepted,restarted.accept(actor,command));
      assertEquals("START_REQUEST_CONFLICT",assertThrows(RunStartException.class,() ->
          restarted.accept(actor,new Command("start-a","task-a","graph-a","3",command.planFingerprint()))).code());
      assertEquals("TASK_RUN_ALREADY_ACTIVE",assertThrows(RunStartException.class,() ->
          restarted.accept(actor,new Command("start-b","task-a","graph-a","2",command.planFingerprint()))).code());
      verifyScopeIsolation(restarted,actor,accepted,command);
      var aborting = restarted.beginAbort(actor,accepted,"USER_CANCELLED");
      var terminal = restarted.finishAbort(actor,aborting);
      assertEquals(Phase.ABORTED,terminal.phase());
      assertEquals(terminal,restarted.accept(actor,command));
      var later = restarted.accept(actor,new Command("start-b","task-a","graph-a","2",command.planFingerprint()));
      assertNotEquals(accepted.runId(),later.runId());
      assertNotEquals(accepted.runScope(),later.runScope());
      restarted.finishAbort(actor,restarted.beginAbort(actor,later,"USER_CANCELLED"));
      assertEquals(1,auditCount(dataSource,accepted));
      verifyAuditProjectionMetadata(dataSource,mapper,accepted);
      verifyAuditFailureRollsBack(dataSource,mapper,tx);
      verifyScopedAuditReplay(dataSource,mapper,tx,auditWorkspace);
    }
  }

  private record ProjectionRow(Event event, boolean due, boolean confirmed) {
    String id() { return event.eventId(); }
  }

  private static void verifyAuditProjectionMetadata(DataSource source,RunStartMapper mapper,Row accepted) throws Exception {
    var original=projection(source,accepted);
    assertTrue(original.due());
    assertFalse(original.confirmed());
    assertEquals(0,mapper.deferRunAuditProjection(original.id(),180_000_000,"unrelated-space"));
    assertEquals(0,mapper.confirmRunAuditProjection(original.id(),"unrelated-space"));
    assertEquals(1,mapper.deferRunAuditProjection(original.id(),180_000_000,accepted.spaceId()));
    assertEquals(new ProjectionRow(original.event(),false,false),projection(source,accepted));
    assertEquals(0,mapper.deferRunAuditProjection(original.id(),180_000_000,accepted.spaceId()));
    // 另一个实例的有效回执仍可确认，迟到失败不能修改已确认行。
    assertEquals(1,mapper.confirmRunAuditProjection(original.id(),accepted.spaceId()));
    assertEquals(0,mapper.confirmRunAuditProjection(original.id(),accepted.spaceId()));
    assertEquals(0,mapper.deferRunAuditProjection(original.id(),180_000_000,accepted.spaceId()));
    assertEquals(new ProjectionRow(original.event(),false,true),projection(source,accepted));
    assertEquals(1,auditCount(source,accepted));
  }

  private static void verifyScopedAuditReplay(DataSource source,RunStartMapper mapper,TransactionTemplate tx,Path workspace) throws Exception {
    var actor=new Actor("tenant-test","org-test","control-audit-replay-"+UUID.randomUUID(),"operator","control-service",Long.MAX_VALUE);
    var store=new MyBatisRunStartStore(mapper,tx,Clock.systemUTC());
    var command=new Command("start-audit-replay","task-audit-replay","graph-a","1",PackageDigest.ofBytes(new byte[]{8}).value());
    var calls=new CopyOnWriteArrayList<byte[]>();
    var expectedEvent=new AtomicReference<Event>();
    var indexedEvent=workspace.resolve("indexed-event.json");
    var replies=new AtomicInteger();
    String token="a".repeat(32);
    var receiver=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    receiver.createContext("/audit-events/",exchange -> {
      try (exchange) {
        if (!"PUT".equals(exchange.getRequestMethod())
            || !("Bearer "+token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          exchange.sendResponseHeaders(403,-1);
          return;
        }
        byte[] payload=exchange.getRequestBody().readNBytes(16_385);
        if (payload.length>16_384) {
          exchange.sendResponseHeaders(413,-1);
          return;
        }
        var event=ControlJson.read(payload,Event.class);
        if (!exchange.getRequestURI().getPath().equals("/audit-events/"+event.eventId()) || !event.equals(expectedEvent.get())) {
          exchange.sendResponseHeaders(409,-1);
          return;
        }
        calls.add(payload);
        int response=replies.incrementAndGet();
        if (response==1) {
          exchange.sendResponseHeaders(503,-1);
          return;
        }
        // 受控索引夹具只写本次事件。首次登记录入本地文件，重传必须携带完全相同的载荷。
        if (!Files.exists(indexedEvent)) {
          Files.write(indexedEvent,payload,StandardOpenOption.CREATE_NEW);
        } else if (!java.util.Arrays.equals(Files.readAllBytes(indexedEvent),payload)) {
          exchange.sendResponseHeaders(409,-1);
          return;
        }
        // 第二次接收已产生索引事实，但不返回约定确认。下一进程必须按原身份补投。
        if (response>2) exchange.getResponseHeaders().set("X-Gewu-Audit-Event-Id",event.eventId());
        exchange.sendResponseHeaders(204,-1);
      }
    });
    receiver.start();
    Row accepted=null;
    Process initial=null;
    Process replacement=null;
    try {
      accepted=store.accept(actor,command);
      var original=projection(source,accepted);
      expectedEvent.set(original.event());
      var origin="http://127.0.0.1:"+receiver.getAddress().getPort();
      var ready=workspace.resolve("original-deferred");
      initial=startAuditProcess(workspace,accepted,origin,token,"INITIAL");
      awaitOriginalProcessDeferred(initial,ready);
      assertTrue(initial.isAlive());
      assertEquals(2,calls.size());
      assertEquals(original.event(),ControlJson.read(Files.readAllBytes(indexedEvent),Event.class));
      assertFalse(projection(source,accepted).confirmed());
      assertEquals(accepted,store.find(actor,command.requestId()));
      assertEquals(1,auditCount(source,accepted));

      // 实际终止原 JVM。补投资格只从原 MySQL 行读取，子进程不传递内存状态。
      initial.destroyForcibly();
      assertTrue(initial.waitFor(10,TimeUnit.SECONDS),"original projection JVM did not terminate");
      replacement=startAuditProcess(workspace,accepted,origin,token,"REPLAY");
      assertNotEquals(initial.pid(),replacement.pid());
      assertTrue(replacement.waitFor(35,TimeUnit.SECONDS),"replacement projection JVM timed out");
      assertEquals(0,replacement.exitValue(),"replacement projection JVM did not confirm the original event");
      // 确认不改变已到期的重试时间。补投资格由 confirmed 和 due 联合判断。
      assertEquals(new ProjectionRow(original.event(),true,true),projection(source,accepted));
      assertEquals(3,calls.size());
      for (byte[] payload : calls) assertArrayEquals(calls.get(0),payload);
      assertArrayEquals(calls.get(0),Files.readAllBytes(indexedEvent));
      assertEquals(1,auditCount(source,accepted));
      assertEquals(accepted,store.accept(actor,command));
      System.out.printf("Scoped audit replay: terminated JVM %d, replacement JVM %d; "
          + "3 HTTP deliveries, 1 indexed event, 1 durable confirmation; original operation unchanged%n",
          initial.pid(),replacement.pid());
    } finally {
      stopAuditProcess(initial);
      stopAuditProcess(replacement);
      receiver.stop(0);
      if (accepted!=null) store.finishAbort(actor,store.beginAbort(actor,accepted,"USER_CANCELLED"));
    }
  }

  private static Process startAuditProcess(Path workspace,Row row,String origin,String token,String mode)
      throws java.io.IOException {
    String executable=ProcessHandle.current().info().command().orElseThrow();
    String classPath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
    var command=new ProcessBuilder(executable,"-cp",classPath,AuditProcess.class.getName(),mode,
        workspace.toString(),System.getProperty("t02.connections"),row.spaceId(),row.operationId(),origin,token);
    return command.redirectErrorStream(true).redirectOutput(workspace.resolve(mode+"-private.log").toFile()).start();
  }

  private static void awaitOriginalProcessDeferred(Process process,Path marker) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(35).toNanos();
    while (!Files.exists(marker)) {
      assertTrue(process.isAlive(),"original projection JVM exited before persisting retry evidence");
      assertTrue(System.nanoTime()<deadline,"original projection JVM timed out before deferring delivery");
      Thread.sleep(50);
    }
  }

  private static void stopAuditProcess(Process process) throws InterruptedException {
    if (process!=null && process.isAlive()) {
      process.destroyForcibly();
      assertTrue(process.waitFor(10,TimeUnit.SECONDS),"projection JVM did not terminate");
    }
  }

  public static final class AuditProcess {
    public static void main(String[] args) throws Exception {
      var settings=new Properties();
      try (var input=Files.newBufferedReader(Path.of(args[2]))) { settings.load(input); }
      assertTrue(settings.getProperty("jdbc.url").matches("jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"));
      String space=args[3],operation=args[4];
      try (var source=ControlPersistence.dataSource(settings)) {
        var mapper=new SqlSessionTemplate(ControlPersistence.sessions(source)).getMapper(RunStartMapper.class);
        var target=new HttpRunAuditTarget(args[5],args[6],Duration.ofSeconds(2));
        var projector=new RunAuditProjector(scopedProjection(source,mapper,space,operation),target,1,Duration.ofMillis(250));
        if ("INITIAL".equals(args[0])) {
          assertEquals(new RunAuditProjector.Result(0,1),projector.deliver());
          awaitAuditRetry(source,space,operation);
          assertEquals(new RunAuditProjector.Result(0,1),projector.deliver());
          assertFalse(projection(source,space,operation).confirmed());
          Files.createFile(Path.of(args[1]).resolve("original-deferred"));
          new CountDownLatch(1).await();
          return;
        }
        assertEquals("REPLAY",args[0]);
        awaitAuditRetry(source,space,operation);
        assertEquals(new RunAuditProjector.Result(1,0),projector.deliver());
        assertEquals(new RunAuditProjector.Result(0,0),projector.deliver());
      }
    }
  }

  private static RunAuditProjector.Repository scopedProjection(DataSource source,RunStartMapper mapper,String space,String operation) {
    var persistence=new MyBatisRunAuditProjection(mapper,new Identity(space));
    // 共享测试库中只读取本用例的启动审计行，确认与延期使用正式 Mapper。
    return new RunAuditProjector.Repository() {
      @Override public List<Event> pending(int limit) {
        try {
          var row=projection(source,space,operation);
          return !row.confirmed() && row.due() ? List.of(row.event()) : List.of();
        } catch (java.sql.SQLException failure) {
          throw new IllegalStateException("AUDIT_FIXTURE_READ_FAILED",failure);
        }
      }

      @Override public void confirm(String id) { persistence.confirm(id); }
      @Override public void defer(String id,Duration delay) { persistence.defer(id,delay); }
    };
  }

  private static void awaitAuditRetry(DataSource source,String space,String operation) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(8).toNanos();
    while (!projection(source,space,operation).due()) {
      assertTrue(System.nanoTime()<deadline,"the original audit row did not become due again");
      Thread.sleep(50);
    }
  }

  private static ProjectionRow projection(DataSource source,Row row) throws java.sql.SQLException {
    return projection(source,row.spaceId(),row.operationId());
  }

  private static ProjectionRow projection(DataSource source,String space,String operation) throws java.sql.SQLException {
    try (var connection=source.getConnection(); var query=connection.prepareStatement("""
        SELECT event_id, operation_id, tenant_id, org_id, space_id, actor_id, service_actor, event_type, created_at,
          projection_retry_after<=CURRENT_TIMESTAMP(6) AS due,
          projection_confirmed_at IS NOT NULL AS confirmed
        FROM task_run_start_audit
        WHERE space_id=? AND operation_id=? AND event_type='START_ACCEPTED'
        """)) {
      query.setString(1,space);
      query.setString(2,operation);
      try (var records=query.executeQuery()) {
        assertTrue(records.next());
        var event=new Event(records.getString("event_id"),records.getString("operation_id"),records.getString("tenant_id"),
            records.getString("org_id"),records.getString("space_id"),records.getString("actor_id"),records.getString("service_actor"),
            records.getString("event_type"),records.getTimestamp("created_at").toInstant());
        var projection=new ProjectionRow(event,records.getBoolean("due"),records.getBoolean("confirmed"));
        assertFalse(records.next());
        return projection;
      }
    }
  }

  private static void verifyScopeIsolation(MyBatisRunStartStore store,Actor actor,Row accepted,Command command) {
    var otherSpace=new Actor("tenant-isolation-test","org-test","control-test-"+UUID.randomUUID(),
        actor.actorId(),actor.serviceActor(),Long.MAX_VALUE);
    var denied=assertThrows(RunStartException.class,() -> store.find(otherSpace,command.requestId()));
    assertEquals(404,denied.status());
    assertEquals("START_REQUEST_NOT_FOUND",denied.code());

    // 同名任务、图和请求在另一个空间使用各自的持久槽位和运行范围。
    var other=store.accept(otherSpace,command);
    try {
      assertEquals(command,other.command());
      assertNotEquals(accepted.operationId(),other.operationId());
      assertNotEquals(accepted.runId(),other.runId());
      assertNotEquals(accepted.runScope(),other.runScope());
      assertEquals(other,store.accept(otherSpace,command));
      assertEquals("START_OPERATION_MISMATCH",
          assertThrows(RunStartException.class,() -> store.beginAbort(otherSpace,accepted,"USER_CANCELLED")).code());
      assertEquals(accepted,store.find(actor,command.requestId()));
      assertEquals(other,store.find(otherSpace,command.requestId()));
    } finally {
      var closing=store.beginAbort(otherSpace,other,"USER_CANCELLED");
      assertEquals(Phase.ABORTED,store.finishAbort(otherSpace,closing).phase());
    }
  }

  private static void verifyAuditFailureRollsBack(DataSource source,RunStartMapper mapper,TransactionTemplate tx)
      throws Exception {
    var now=Clock.systemUTC().instant();
    var deadline=now.plusSeconds(10);
    var clock=Clock.fixed(now,ZoneOffset.UTC);
    var actor=new Actor("tenant-test","org-test","control-audit-"+UUID.randomUUID(),"operator","control-service",deadline.toEpochMilli());
    var normal=new MyBatisRunStartStore(mapper,tx,clock);
    var afterExpiry=Clock.fixed(deadline,ZoneOffset.UTC);
    var renewed=new Actor(actor.tenantId(),actor.orgId(),actor.spaceId(),actor.actorId(),actor.serviceActor(),deadline.plusSeconds(30).toEpochMilli());
    var recoveredStore=new MyBatisRunStartStore(mapper,tx,afterExpiry);
    var digest=PackageDigest.ofBytes(new byte[]{9}).value();
    var existing=normal.accept(actor,new Command("existing","task-existing","graph-a","1",digest));
    var request=new Command("audit-fault","task-audit-fault","graph-a","1",digest);
    var observed=new AtomicReference<Row>();
    var failingMapper=mock(RunStartMapper.class,delegatesTo(mapper));
    doAnswer(call -> {
      Row candidate=call.getArgument(1);
      assertEquals(actor.spaceId(),candidate.spaceId());
      assertEquals(request.requestId(),candidate.requestId());
      // 只在本用例注入零写入，其余 SQL 仍在实际 MySQL 事务中执行。
      observed.set(candidate);
      return 0;
    }).when(failingMapper).audit(anyString(),any(Row.class),eq("START_ACCEPTED"));
    try {
      var failing=new MyBatisRunStartStore(failingMapper,tx,clock);
      assertEquals("START_ATOMIC_WRITE_FAILED",
          assertThrows(IllegalStateException.class,() -> failing.accept(actor,request)).getMessage());
      var restarted=new MyBatisRunStartStore(mapper,tx,clock);
      assertEquals(existing,restarted.find(actor,existing.requestId()));
      assertEquals("START_REQUEST_NOT_FOUND",
          assertThrows(RunStartException.class,() -> restarted.find(actor,request.requestId())).code());
      assertNull(tx.execute(status -> mapper.lockTask(actor,request.taskId())));
      assertNotNull(observed.get());
      assertEquals(0,auditCount(source,observed.get()));

      // 同一账户授权的既定期限不能因审计失败而延长。
      var expired=new MyBatisRunStartStore(failingMapper,tx,afterExpiry);
      assertEquals("START_IDENTITY_EXPIRED",
          assertThrows(RunStartException.class,() -> expired.find(actor,existing.requestId())).code());
      assertEquals("START_IDENTITY_EXPIRED",
          assertThrows(RunStartException.class,() -> expired.accept(actor,request)).code());
      verify(failingMapper,times(1)).audit(anyString(),any(Row.class),eq("START_ACCEPTED"));

      var recovered=recoveredStore.accept(renewed,request);
      assertNotEquals(observed.get().operationId(),recovered.operationId());
      assertEquals(recovered,recoveredStore.accept(renewed,request));
      assertEquals(1,auditCount(source,recovered));
      recoveredStore.finishAbort(renewed,recoveredStore.beginAbort(renewed,recovered,"USER_CANCELLED"));
    } finally {
      recoveredStore.finishAbort(renewed,recoveredStore.beginAbort(renewed,existing,"USER_CANCELLED"));
    }
  }

  private static int auditCount(DataSource source,Row row) throws Exception {
    try (var connection=source.getConnection(); var query=connection.prepareStatement("""
        SELECT COUNT(*) FROM task_run_start_audit WHERE space_id=? AND operation_id=? AND event_type='START_ACCEPTED'
        """)) {
      query.setString(1,row.spaceId());
      query.setString(2,row.operationId());
      try (var rows=query.executeQuery()) {
        assertTrue(rows.next());
        return rows.getInt(1);
      }
    }
  }

  // 允许的数据库主机由测试环境独立指定。缺失或格式不合法时，在打开连接前拒绝。
  private static String approvedMysqlHostPattern() {
    String host = System.getenv("GEWU_IT_MYSQL_HOST");
    if (host == null || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) {
      throw new IllegalStateException("GEWU_IT_MYSQL_HOST required for external tests");
    }
    return java.util.regex.Pattern.quote(host);
  }
}
