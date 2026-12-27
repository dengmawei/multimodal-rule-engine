package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import io.gewu.platform.control.api.ManagedRunController;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation;
import io.gewu.platform.control.domain.StageProgress;
import io.gewu.platform.json.WorkbenchMessages;
import io.gewu.platform.json.WorkbenchObservation;
import io.gewu.platform.plan.BackupObservation;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.Clock;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunTransferMapper;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅由隔离脚本显式选择。两次创建连接池及 Mapper，禁止以内存对象代替提交后查证。 */
class ManagedRunMysqlProbe extends ManagedRunSample {
  ManagedRunMysqlProbe() throws Exception { super(); }

  static HikariDataSource openPool() {
    var config = new Properties();
    config.setProperty("jdbc.url", "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("RUN_TEST_PORT"))
        + "/run_test?allowPublicKeyRetrieval=true&sslMode=DISABLED");
    config.setProperty("jdbc.username", "run_test");
    config.setProperty("jdbc.password", System.getenv("RUN_TEST_SECRET"));
    return ControlPersistence.dataSource(config);
  }

  static ManagedRunLifecycle lifecycle(HikariDataSource pool,
                                       ManagedRunLifecycle.AuthoritySource source) throws Exception {
    var sql = new SqlSessionTemplate(ControlPersistence.sessions(pool));
    return new ManagedRunLifecycle(sql.getMapper(RunTransferMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(pool)), source);
  }

  @Test void scopedCommandReceipts() throws Exception {
    var clock = Clock.systemUTC();
    var command = new Command(new Scope(scope.space(), scope.rules(), id("http-run")), id("missing"), 0,
        START, id("v1"), plans.get(1).fingerprint(), first, null, null, true);
    var grant = new ManagedRunHost.Policy("tenant", "org", "plant", "service", actor.value(),
        "pump", "http-run", Long.MAX_VALUE, Set.of(START, REVOKE));
    var host = new ManagedRunHost(() -> new ManagedRunHost.Policy[]{grant}, clock);
    var auth = mock(RunPreparationAuthority.class);
    var token = "Bearer " + "t".repeat(40);
    var viewer = new SampleObservation.Viewer("tenant", "org", "plant", actor.value(), "service", Long.MAX_VALUE);
    when(auth.authorizeObservation(token, "plant")).thenReturn(viewer);
    when(auth.authorize(token, "plant")).thenReturn(new RunStart.Actor("tenant", "org", "plant",
        actor.value(), "service", Long.MAX_VALUE));

    try (var pool = openPool()) {
      var sql = new SqlSessionTemplate(ControlPersistence.sessions(pool));
      var runs = lifecycle(pool, host);
      var service = new ManagedRunCommands(auth, host, runs, sql.getMapper(RunTransferMapper.class), clock);
      var mvc = MockMvcBuilders.standaloneSetup(new ManagedRunController(service)).build();
      var base = "/api/control/spaces/plant/rules/pump/managed-runs/http-run";
      var path = base + "/commands/missing";
      var body = ControlJson.write(new ManagedRunCommands.Confirmation("0", START, "v1",
          command.fingerprint().value(), true));
      // 同图编辑意向未形成有效计划时，不能从回放或前端确认反向构造正式准入。
      var graphRequest = new RunStart.Command("missing", "task", "pump", "1", digest("plan").value());
      when(auth.plan(eq(token), any(), eq(graphRequest)))
          .thenThrow(new RunStartException("GRAPH_PLAN_NOT_VALID", 409));
      assertEquals("GRAPH_PLAN_NOT_VALID", assertThrows(RunStartException.class,
          () -> service.publish(token, command, graphRequest, null, null, () -> true)).code());
      assertThrows(Refused.class, () -> service.publish(token, command,
          new RunStart.Command("another", "task", "pump", "1", digest("plan").value()), null, null, () -> true));
      mvc.perform(get(base)).andExpect(status().isUnauthorized());
      mvc.perform(post(path).header("Authorization", token).contentType("application/json").content(body))
          .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RUN_PREPARATION_REQUIRED"));
      mvc.perform(get(path).header("Authorization", token)).andExpect(status().isNotFound());
      mvc.perform(post(path).header("Authorization", token).contentType("application/json")
          .content(body.replace("{", "{\"permit\":\"bad\","))).andExpect(status().isBadRequest());

      var proof = evidence(command, State.empty());
      var restored = new HashMap<Slot, Image>();
      proof.restored().forEach((slot, img) -> restored.put(slot, new Image(
          new Boundary(slot.at(command.scope(), command.version()), 0, 0, img.head().frameDigest()),
          img.positions(), img.format(), img.checkpoint(), img.inbox(), img.delivery(), img.cells(),
          img.actions(), img.alarms(), img.windows(), img.pendingDelivery(), img.pendingHandoff())));
      var approved = new ManagedRunLifecycle.Evidence(proof.compiled(), sdk, codec, proof.calendars(),
          proof.reservation(), proof.cuts(), restored, proof.restoreBytes());
      String receipt;
      try (var registration = host.prepare(actor, command, approved, () -> true)) {
        receipt = mvc.perform(post(path).header("Authorization", token).contentType("application/json").content(body))
            .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("START"))
            .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
      }
      assertFalse(receipt.contains("permit"));
      assertFalse(receipt.contains("session1"));
      var actual = runs.lookup(actor, command).orElseThrow().state().grants().get(0);
      var owner = authority(actual, actual.origin());
      var observations = new PointRunObservations(auth::authorizeObservation);
      var partitions = new PartitionAuthority(runs, sql.getMapper(RunTransferMapper.class), clock);
      var graph = new WorkbenchMessages.GraphRef("plant", "pump", "1");
      var context = new WorkbenchMessages.Context(graph, "http-run", "G1", "kafka-source", "meter", "e1",
          0, 10000, 11000);
      var window = new StageProgress.Window(context, WorkbenchObservation.Branch.COMPLETE,
          WorkbenchObservation.State.WAITING, null, 8000L, WorkbenchObservation.Commit.NOT_OBSERVED, List.of());
      var compute = StageProgress.Compute.from(owner, new StageProgress.Lag(1, 128L, 100L), null, null, null);
      var query = new BackupObservation.Query(first.workerId(), "plant", "kafka-source");
      var backup = new StageProgress.Backup(new BackupObservation(query, BackupObservation.State.RETRYING,
          10000, null), new StageProgress.Lag(1, 128L, 250L));
      var point = new StageProgress(window, null, compute, null, null, List.of(), backup);
      try (var session = host.attach(first, owner.head().partition(), () -> true);
           var stages = new ManagedStageSession(runs, partitions, observations, PointRunObservations.scope(viewer, "plant"),
               command.scope(), graph, command.version(), Set.of(id("G1")), Set.of(id("kafka-source")),
               Set.of(), null, null)) {
        assertThrows(Refused.class, () -> stages.record(second, owner, point));
        stages.record(first, owner, point);
        var page = observations.stages().progress(token, "plant", "http-run", 0, 16);
        assertEquals(point, page.items().get(0).progress());
        assertTrue(page.items().get(0).signals().contains(StageProgress.Signal.BACKUP_LAG));
        Files.writeString(Path.of("target/managed-progress.json"), ControlJson.write(page));
      }
      assertThrows(io.gewu.platform.control.domain.RunStartException.class,
          () -> observations.stages().progress(token, "plant", "http-run", 0, 16));
      mvc.perform(get(path).header("Authorization", token)).andExpect(content().string(receipt));
      mvc.perform(post(path).header("Authorization", token).contentType("application/json")
          .content(body.replace("v1", "v2"))).andExpect(status().isConflict());
      mvc.perform(post(base + "/commands/stop").header("Authorization", token).contentType("application/json")
          .content(ControlJson.write(new ManagedRunCommands.Confirmation("1", REVOKE, null, null, true))))
          .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("INTERRUPTED"));
      mvc.perform(get(path).header("Authorization", token)).andExpect(content().string(receipt));
      mvc.perform(get(base).header("Authorization", token)).andExpect(jsonPath("$.revision").value("2"))
          .andExpect(jsonPath("$.interrupted").value(true));
      when(auth.authorizeObservation(token, "plant")).thenReturn(new SampleObservation.Viewer("other", "org",
          "plant", actor.value(), "service", Long.MAX_VALUE));
      mvc.perform(get(path).header("Authorization", token)).andExpect(status().isForbidden());
      Files.writeString(Path.of("target/managed-start.json"), receipt);
    }
  }

  @Test void commitRaceReopenRollbackRevoke() throws Exception {
    var start = cmd("start", 0, START, "v1", 2);
    var move = cmd("move", 1, MOVE, "v1", 2);
    var output = new ArrayList<String>();
    Decision initial;
    Decision moved;
    Command winner;
    try (var pool = openPool()) {
      var runs = lifecycle(pool, this);
      initial = runs.execute(actor, start);
      assertEquals("START", initial.result());
      assertEquals(initial, runs.execute(actor, start));
      assertThrows(SecurityException.class, () -> runs.lookup(id("other"), start));
      assertThrows(Refused.class, () -> runs.execute(actor, cmd("start", 0, START, "v2", 2)));
      assertEquals("VERSION_ALREADY_USED", runs.execute(actor, cmd("reuse", 1, SWITCH, "v1", 1)).result());
      denied = true;
      assertEquals("AUTHORIZATION_CHANGED", runs.execute(actor, cmd("deny", 1, MOVE, "v1", 2)).result());
      denied = false;
      alarm = window = delivery = true;
      var change = cmd("switch", 1, SWITCH, "v2", 1);
      assertEquals("OLD_VERSION_OWNS_ALARM", runs.execute(actor, change).result());
      output.add("start v1 revision=1 partitions=2 replay=same scope=protected reuse=blocked authorization=blocked");
      output.add("switch refused OLD_VERSION_OWNS_ALARM A1");

      var pool2 = Executors.newFixedThreadPool(2);
      try {
        var gate = new CyclicBarrier(2);
        var other = cmd("race", 1, MOVE, "v1", 2);
        var jobs = List.of(move, other).stream().map(c -> pool2.submit(() -> {
          gate.await(10, TimeUnit.SECONDS);
          return runs.execute(actor, c);
        })).toList();
        var results = List.of(jobs.get(0).get(20, TimeUnit.SECONDS), jobs.get(1).get(20, TimeUnit.SECONDS));
        assertEquals(Set.of("MOVE", "CONTROL_REVISION_CHANGED"), Set.of(results.get(0).result(), results.get(1).result()));
        moved = results.stream().filter(d -> "MOVE".equals(d.result())).findFirst().orElseThrow();
        winner = moved.command();
        assertEquals(Set.of(id("A1")), moved.state().grants().get(0).origin().alarms());
        assertEquals(initial.state().grants().get(1), moved.state().grants().get(1));
        output.add("race MOVE=1 CONTROL_REVISION_CHANGED=1 p0=session2 epoch=2 p1=unchanged A1 W1 attempt1 retained");
      } finally {
        pool2.shutdownNow();
      }
    }

    try (var pool = openPool()) {
      var runs = lifecycle(pool, this);
      assertEquals(moved, runs.lookup(actor, winner).orElseThrow());
      assertEquals(initial, runs.execute(actor, start));
      var old = initial.state().grants().get(0);
      var current = moved.state().grants().get(0);
      assertThrows(Refused.class, () -> runs.reserve(scope, first, authority(old, old.origin()), () -> fail()));
      // 即使套用刚签发的新许可，也不能从旧快照或不同摘要的同序号起点恢复领取。
      var stale = authority(current, old.origin());
      assertEquals("SOURCE_PREFIX_REGRESSED", assertThrows(Refused.class,
          () -> runs.reserve(scope, second, stale, () -> fail())).getMessage());
      var head = current.origin().head();
      var live = authority(current, current.origin());
      var fork = new Boundary(head.partition(), head.ownerEpoch(), head.commitSeq(), digest("fork"));
      var forged = new Authority(fork, current.epoch(),
          current.permit(), live.nextPositions(), codec, null);
      assertEquals("SOURCE_PREFIX_REGRESSED", assertThrows(Refused.class,
          () -> runs.reserve(scope, second, forged, () -> fail())).getMessage());
      var sameHead = new Authority(head, current.epoch(), current.permit(), stale.nextPositions(), codec, null);
      assertEquals("SOURCE_PREFIX_REGRESSED", assertThrows(Refused.class,
          () -> runs.requireCurrent(scope, second, sameHead)).getMessage());
      var ahead = new Boundary(head.partition(), current.epoch(), head.commitSeq() + 1, digest("ahead"));
      var regressed = new Authority(ahead, current.epoch(), current.permit(), stale.nextPositions(), codec, null);
      assertEquals("SOURCE_PREFIX_REGRESSED", assertThrows(Refused.class,
          () -> runs.requireCurrent(scope, second, regressed)).getMessage());
      output.add("new permit rejected old origin, same-sequence fork, changed position and later input regression");
      runs.reserve(scope, second, live, () -> output.add("reopen old=fenced new=accepted"));
      alarm = window = delivery = false;
      var refused = cmd("switch", 1, SWITCH, "v2", 1);
      assertEquals("OLD_VERSION_OWNS_ALARM", runs.execute(actor, refused).result());
      var merge = runs.execute(actor, cmd("merge", 2, SWITCH, "v2", 1));
      assertEquals("SWITCH", merge.result());
      assertEquals(16, merge.state().grants().get(0).origin().cells().size());
      var back = runs.execute(actor, cmd("rollback", 3, ROLLBACK, "v3", 2));
      assertEquals("ROLLBACK", back.result());
      assertEquals(4, back.state().grants().get(0).epoch());
      assertThrows(Refused.class, () -> runs.reserve(scope, second, authority(current, current.origin()), () -> fail()));
      output.add("merge v2 2->1 epoch=3 keys=16 rollback v3 1->2 epoch=4 stale=fenced");

      var stop = runs.execute(actor, cmd("stop", 4, REVOKE, null, 0));
      assertEquals("INTERRUPTED", stop.result());
      assertEquals(back.state().grants(), stop.state().grants());
      for (var grant : back.state().grants())
        assertThrows(Refused.class, () -> runs.reserve(scope, first, authority(grant, grant.origin()), () -> fail()));
      output.add("revoke revision=5 INTERRUPTED grants=preserved writes=blocked");
    }
    Files.write(Path.of("target/run-transfer.txt"), output);
  }
}
