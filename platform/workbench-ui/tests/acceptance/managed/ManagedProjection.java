package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunTransferMapper;
import java.nio.file.*;
import java.util.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅供工作台联验。使用控制服务测试宿主和隔离控制库，输出显式白名单，原许可与恢复材料留在服务侧。 */
public final class ManagedProjection extends ManagedRunSample {
  private final Map<String,Object> samples = new TreeMap<>();
  private ManagedRunLifecycle runs;
  private RunTransferMapper mapper;
  private TransactionTemplate tx;

  private ManagedProjection() throws Exception { super(); }

  private HikariDataSource connect() throws Exception {
    var props = new Properties();
    props.setProperty("jdbc.url", "jdbc:mysql://127.0.0.1:" + Integer.parseInt(System.getenv("RUN_TEST_PORT"))
        + "/run_test?allowPublicKeyRetrieval=true&sslMode=DISABLED");
    props.setProperty("jdbc.username", "run_test");
    props.setProperty("jdbc.password", System.getenv("RUN_TEST_SECRET"));
    var pool = ControlPersistence.dataSource(props);
    mapper = new SqlSessionTemplate(ControlPersistence.sessions(pool)).getMapper(RunTransferMapper.class);
    tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
    runs = new ManagedRunLifecycle(mapper, tx, this);
    return pool;
  }

  private static Object partition(Grant grant) {
    var image = grant.origin();
    var positions = new TreeMap<String,String>();
    image.positions().forEach((k,v) -> positions.put(k, v.toString()));
    var result = new TreeMap<String,Object>();
    result.put("stage", grant.slot().stage().value());
    result.put("partition", grant.slot().partition().value());
    result.put("worker", grant.worker().workerId());
    result.put("epoch", Long.toString(grant.epoch()));
    result.put("originCommit", Long.toString(image.head().commitSeq()));
    result.put("positions", positions);
    result.put("keys", image.cells().size());
    result.put("alarms", image.alarms().stream().map(id -> id.value()).sorted().toList());
    result.put("windows", image.windows().stream().map(id -> id.value()).sorted().toList());
    result.put("pendingDelivery", image.pendingDelivery());
    result.put("pendingHandoff", image.pendingHandoff());
    return result;
  }

  // 当前状态独立读取，历史决定只记录当时的结果。未命中或模拟丢响应时不泄露结论。
  private void capture(String name, Command cmd, Optional<Decision> receipt) {
    authorize(actor, cmd);
    var state = tx.execute(status -> ControlJson.read(mapper.lock(scope).getBytes(java.nio.charset.StandardCharsets.UTF_8),
        State.class));
    var plan = state.plan();
    var calendars = plan.calendars().stream().map(b -> Map.of(
        "node", b.node().value(), "id", b.calendar().ref().resourceId().value(),
        "version", b.calendar().ref().version().value(), "zone", b.calendar().zoneId(),
        "views", b.views().stream().map(Enum::name).sorted().toList())).toList();
    var command = new TreeMap<String,Object>();
    command.put("request", cmd.request().value());
    command.put("operation", cmd.operation().name());
    command.put("base", Long.toString(cmd.revision()));
    command.put("target", cmd.version() == null ? null : cmd.version().value());
    command.put("worker", cmd.target() == null ? null : cmd.target().workerId());
    command.put("move", cmd.move() == null ? null : Map.of("stage", cmd.move().stage().value(),
        "partition", cmd.move().partition().value()));
    command.put("switchMillis", Objects.toString(cmd.switchMillis(), null));
    command.put("decision", receipt.map(d -> {
      assertEquals(cmd, d.command());
      return Map.of("result", d.result(), "revision", Long.toString(d.state().revision()),
          "version", d.state().plan().version().value());
    }).orElse(null));
    samples.put(name, Map.of("space", scope.space().value(), "graph", scope.rules().value(),
        "run", scope.run().value(), "revision", Long.toString(state.revision()), "version", plan.version().value(),
        "interrupted", state.interrupted(), "calendars", calendars, "command", command,
        "partitions", state.grants().stream().map(ManagedProjection::partition).toList()));
  }

  private Decision check(Command cmd, String expected) {
    var decision = runs.execute(actor, cmd);
    assertEquals(expected, decision.result());
    var read = runs.lookup(actor, cmd);
    assertEquals(decision, read.orElseThrow());
    capture(cmd.request().value(), cmd, read);
    return decision;
  }

  private void exercise() throws Exception {
    var move = cmd("move", 1, MOVE, "v1", 2);
    var rejected = cmd("alarm", 1, SWITCH, "v2", 1);
    Decision moved;
    try (var pool = connect()) {
      var start = check(cmd("start", 0, START, "v1", 2), "START");
      denied = true;
      check(cmd("denied", 1, MOVE, "v1", 2), "AUTHORIZATION_CHANGED");
      denied = false;
      unknown = true;
      check(cmd("unknownCommit", 1, MOVE, "v1", 2), "QUERY_ORIGINAL_COMMIT");
      unknown = false;
      alarm = window = delivery = true;
      check(rejected, "OLD_VERSION_OWNS_ALARM");
      assertTrue(runs.lookup(actor, move).isEmpty());
      moved = runs.execute(actor, move);
      assertEquals("MOVE", moved.result());
      assertEquals(start.state().grants().get(1), moved.state().grants().get(1));
      capture("lost", move, Optional.empty());
    }
    try (var pool = connect()) {
      assertThrows(SecurityException.class, () -> runs.lookup(id("other"), move));
      var found = runs.lookup(actor, move);
      assertEquals(moved, found.orElseThrow());
      capture("move", move, found);
      check(cmd("stale", 1, MOVE, "v1", 2), "CONTROL_REVISION_CHANGED");
      alarm = false;
      check(cmd("window", 2, SWITCH, "v2", 1), "OLD_VERSION_OWNS_WINDOW");
      window = false;
      check(cmd("delivery", 2, SWITCH, "v2", 1), "PREDECESSOR_OUTSTANDING");
      delivery = false;
      var b = branches.get(0);
      branches = List.of(new Branch(node, b.resource(), b.calendar(), Set.of(View.NATURAL_DAY)));
      check(cmd("calendar", 2, SWITCH, "v2", 1), "NO_COMMON_BOUNDARY/meter/NATURAL_DAY");
      branches = List.of(b);
      var merged = check(cmd("merge", 2, SWITCH, "v2", 1), "SWITCH");
      var back = check(cmd("rollback", 3, ROLLBACK, "v3", 2), "ROLLBACK");
      assertEquals(moved.state().plan().fingerprint(), merged.state().previous());
      assertEquals(merged.state().previous(), back.state().plan().fingerprint());
      assertNotEquals(moved.state().plan().version(), back.state().plan().version());
      capture("history", rejected, runs.lookup(actor, rejected));
      check(cmd("stop", 4, REVOKE, null, 0), "INTERRUPTED");
    }
  }

  public static void main(String[] args) throws Exception {
    var probe = new ManagedProjection();
    probe.exercise();
    Files.writeString(Path.of(args[0]), ControlJson.write(probe.samples));
  }
}
