package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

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
