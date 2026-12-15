package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleIngress.*;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.json.AppendEventJsonCodec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 独立测试持久接管适配，不改运行门。生产门和权限由四服务联验验证。 */
class SampleIngressExternalIT {
  @Test @Timeout(90) void handoffCommitsAllBranchesAndKeepsOneDurableReceiptAcrossDuplicates() throws Exception {
    var settings = new Properties();
    try (var reader=Files.newBufferedReader(Path.of(System.getProperty("t02.connections")))) { settings.load(reader); }
    assertTrue(settings.getProperty("jdbc.url").matches("jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"));
    try (var source=ControlPersistence.dataSource(settings)) {
      try (var connection=source.getConnection()) {
        assertEquals("gewu_it",connection.getCatalog());
        var runner = new ScriptRunner(connection);
        runner.setLogWriter(null);
        runner.setErrorLogWriter(null);
        runner.setStopOnError(true);
        for (String migration : List.of("V001__task_run_start.sql","V002__task_run_scope_history.sql",
            "V003__task_worker_preparation.sql","V004__task_initial_unit_authority.sql","V005__task_sample_source.sql",
            "V006__task_sample_ingress_inbox.sql","V007__task_sample_execution.sql","V008__task_sample_termination.sql",
            "V009__task_sample_key_state.sql","V010__task_sample_worker_recovery.sql","V011__task_sample_pause.sql",
            "V012__task_sample_stop_checkpoint.sql","V013__task_sample_resume_claim.sql","V014__task_sample_delivery.sql",
            "V015__task_sample_recovery_candidate.sql")) {
          if (migration.startsWith("V007")) {
            try (var applied = connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_termination",null)) {
              if (applied.next()) continue;
            }
          }
          if (migration.startsWith("V008")) {
            try (var applied = connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_recovery",null)) {
              if (applied.next()) continue;
            }
          }
          if (migration.startsWith("V010")) {
            try (var applied=connection.getMetaData().getTables(connection.getCatalog(),null,"task_sample_pause",null)) {
              if (applied.next()) continue;
            }
          }
          try (var reader=new java.io.InputStreamReader(getClass().getResourceAsStream("/db/migration/"+migration),
              StandardCharsets.UTF_8)) { runner.runScript(reader); }
        }
      }
      var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
      var mapper = new SqlSessionTemplate(ControlPersistence.sessions(source)).getMapper(RunStartMapper.class);
      var store = new MyBatisRunStartStore(mapper,tx,Clock.systemUTC());
      var actor = new Actor("tenant-test","org-test","ingress-test-"+UUID.randomUUID(),"operator","control-service",Long.MAX_VALUE);
      var run = store.accept(actor,new Command("start","task","graph","1",digest("plan")));
      var unstaged=store.readSampleObservation(actor,run.requestId());
      assertNull(unstaged.stagedRecords());
      assertNull(unstaged.admittedPosition());
      assertNull(unstaged.recoveryConfirmedPosition());
      var ingress = new MyBatisSampleIngress(mapper);
      var first = Lane.initial(run.operationId(),run.runScope(),"source","edge-a","exchange-a","target","input-a");
      var second = Lane.initial(run.operationId(),run.runScope(),"source","edge-b","exchange-b","target","input-b");
      var lanes = java.util.stream.Stream.of(first,second).sorted(Comparator.comparing(Lane::laneId)).toList();
      var material = new SampleInput.Source(run.operationId(),run.runId(),run.runScope(),digest("spec"),"source",
          "source",digest("connector"),"sample","source-node","out",2,digest("fixture-manifest"));
      var binding = new SampleIngress.Source(run.operationId(),run.runScope(),"decision",digest("layout"),
          material.manifestDigest(),1,0);
      tx.executeWithoutResult(status -> {
        assertNotNull(mapper.lock(actor,run.requestId()));
        assertEquals(1,mapper.insertSampleSource(material));
        assertEquals(2,mapper.insertSampleRecords(material,List.of(sample(1,"300.00"),sample(2,"301.00"))));
        assertEquals("READY",ingress.register(run,new Registration(binding,lanes)).state());
      });
      assertEquals("SAMPLE_INGRESS_GAP",assertThrows(RunStartException.class,
          () -> admit(tx,mapper,ingress,actor,run,2)).code());
      tx.executeWithoutResult(status -> {
        assertNotNull(mapper.lock(actor,run.requestId()));
        assertEquals(2,ingress.accept(run,mapper.ingressSource(run),1).deliveries().size());
        // 生产调用在事务提交后才形成 HTTP 回执，回滚必须保留原来源与三个序号的完整起点。
        status.setRollbackOnly();
      });
      assertEquals(0,ingress.ready(run).source().acceptedPosition());
      assertEquals(0,store.readSampleObservation(actor,run.requestId()).inboxDeliveries());
      assertTrue(mapper.inboxDeliveries(run,1).isEmpty());
      assertEquals(0,ingress.ready(run).inboxes().get(0).acceptedSequence());
      assertTrue(ingress.ready(run).lanes().stream().allMatch(lane -> lane.acceptedSequence()==0));
      var accepted = admit(tx,mapper,ingress,actor,run,1);
      assertEquals("DURABLE_ACCEPTED",accepted.state());
      assertEquals(List.of(1L,1L),accepted.deliveries().stream().map(Delivery::edgeSequence).toList());
      assertEquals(List.of(1L,2L),accepted.deliveries().stream().map(Delivery::unitSequence).toList());

      var restartedMapper = new SqlSessionTemplate(ControlPersistence.sessions(source)).getMapper(RunStartMapper.class);
      var restarted = new MyBatisSampleIngress(restartedMapper);
      assertEquals(accepted,restarted.receipt(run,1));
      assertEquals(accepted,admit(tx,restartedMapper,restarted,actor,run,1));
      var duplicateA = CompletableFuture.supplyAsync(() -> admit(tx,mapper,ingress,actor,run,2));
      var duplicateB = CompletableFuture.supplyAsync(() -> admit(tx,restartedMapper,restarted,actor,run,2));
      var acceptedSecond = duplicateA.get(20,TimeUnit.SECONDS);
      assertEquals(acceptedSecond,duplicateB.get(20,TimeUnit.SECONDS));
      assertEquals(List.of(2L,2L),acceptedSecond.deliveries().stream().map(Delivery::edgeSequence).toList());
      assertEquals(List.of(3L,4L),acceptedSecond.deliveries().stream().map(Delivery::unitSequence).toList());
      assertEquals(4,restarted.ready(run).inboxes().get(0).acceptedSequence());
      assertEquals(2,restarted.ready(run).source().acceptedPosition());
      var observed=store.readSampleObservation(actor,run.requestId());
      assertEquals(2,observed.stagedRecords());
      assertEquals(2,observed.admittedPosition());
      assertEquals(4,observed.inboxDeliveries());
      assertEquals(0,observed.settledPositions());
      assertEquals(0,observed.capturedEffects());
      assertNull(observed.targetId());
      var aborting = store.beginAbort(actor,run,"USER_CANCELLED");
      assertEquals("SAMPLE_INPUT_SETTLEMENT_REQUIRED",assertThrows(RunStartException.class,
          () -> store.finishAbort(actor,aborting)).code());
      assertEquals(acceptedSecond,restarted.receipt(run,2));
    }
  }

  private static Receipt admit(TransactionTemplate tx,RunStartMapper mapper,MyBatisSampleIngress ingress,
      Actor actor,Row run,int position) {
    return tx.execute(status -> {
      assertNotNull(mapper.lock(actor,run.requestId()));
      return ingress.accept(run,mapper.ingressSource(run),position);
    });
  }

  private static SampleInput.StoredRecord sample(int position,String temperature) {
    var eventId = new Identity("event-"+position);
    var payload = new ObjectValue(Map.of("temperature",new DecimalValue(new BigDecimal(temperature))));
    var event = new EventRecord(eventId,new OutputRecord("measurement",new TextValue("D1"),new TimestampValue(1735689600,0),
        payload,new Quality(Set.of("ORIGINAL_VALID"),null,List.of()),new RecordChange.Append()),Map.of());
    var body = new AppendEventJsonCodec().encode(event);
    return new SampleInput.StoredRecord(position,eventId.value(),digest(body),body);
  }

  private static String digest(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value();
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
