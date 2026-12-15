package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.sdk.NodeRequirements;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 真实 MySQL 验证交换责任和终结证据的原子性。不替代完整安装、Worker 和生产入口验收。 */
class BoundedStageExchangeExternalIT {
  @Test @Timeout(90)
  void terminalRollsBackWithItsDeliveryThenReopensAfterDatabaseReconnect() throws Exception {
    var settings = TimeInputExternalIT.configuration(Path.of(System.getProperty("t02.connections")));
    var operation = "bounded-exchange-it-" + UUID.randomUUID();
    var run = new RunStart.Row(operation, "tenant-test", "org-test", "fixture", "actor", "service", "request",
        "task", "graph", "1", null, "run", "scope", RunStart.Phase.PREPARED, null, null, null, null);
    var edge = edge();
    var evidence = PackageDigest.ofBytes("confirmed-stage-frame".getBytes(StandardCharsets.UTF_8)).value();
    var horizon = time(40);
    var publication = time(41);
    boolean fixtureReady = false;
    try {
      try (var source = ControlPersistence.dataSource(settings)) {
        for (var migration : List.of("V028__task_stage_exchange.sql", "V029__task_stage_watermark_publication.sql",
            "V030__task_stage_terminal_publication.sql")) {
          TimeInputExternalIT.applyMigration(source, migration);
        }
        fixtureReady = true;
        var session = new SqlSessionTemplate(ControlPersistence.sessions(source));
        var exchange = new MyBatisStageExchange(session.getMapper(StageExchangeMapper.class), 32);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.executeWithoutResult(status -> {
          exchange.watermark(run, edge, evidence, "previous-W", horizon, true);
          exchange.data(run, edge, evidence, "tail-effect", tail(), true);
        });
        String initial = exchange.recoveryDigest(run, true);
        transaction.executeWithoutResult(status -> {
          exchange.end(run, edge.fromStage(), edge, evidence, "original-end", horizon, publication, 1);
          status.setRollbackOnly();
        });
        assertEquals(initial, exchange.recoveryDigest(run, true));
        assertNull(exchange.endPublication(run, edge));
        transaction.executeWithoutResult(status ->
            exchange.end(run, edge.fromStage(), edge, evidence, "original-end", horizon, publication, 1));
      }

      // 新数据源和 SqlSession 从真实表重取同一位置。先前水位线和尾部 DATA 都必须先结算。
      try (var source = ControlPersistence.dataSource(settings)) {
        var session = new SqlSessionTemplate(ControlPersistence.sessions(source));
        var exchange = new MyBatisStageExchange(session.getMapper(StageExchangeMapper.class), 32);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.executeWithoutResult(status -> {
          var watermark = exchange.head(run, edge);
          assertEquals(Kind.WATERMARK, watermark.input().kind());
          exchange.settle(watermark);
          var data = exchange.head(run, edge);
          assertEquals(Kind.DATA, data.input().kind());
          assertEquals(tail(), data.input().eventPayload());
          exchange.settle(data);
          var terminal = exchange.head(run, edge);
          assertEquals(Kind.INPUT_END, terminal.input().kind());
          assertEquals(40_000, terminal.terminal().analysisEndMillis());
          assertEquals(41_000, terminal.terminal().publicationMillis());
          assertEquals(55_000, terminal.terminal().targetMillis());
          assertEquals(40_000L, terminal.after().settledWatermark());
          exchange.requireReplay(run, terminal.input());
          exchange.end(run, edge.fromStage(), edge, evidence, "original-end", horizon, publication, 1);
          exchange.settle(terminal);
          assertNull(exchange.head(run, edge));
        });
      }
    } finally {
      if (fixtureReady) {
        try (var source = ControlPersistence.dataSource(settings)) {
          var jdbc = new JdbcTemplate(source);
          jdbc.update("DELETE FROM task_stage_terminal_publication WHERE operation_id = ?", operation);
          jdbc.update("DELETE FROM task_stage_exchange_delivery WHERE operation_id = ?", operation);
          jdbc.update("DELETE FROM task_stage_exchange_lane WHERE operation_id = ?", operation);
        }
      }
    }
  }

  private static ExchangeSpec edge() {
    var key = new EventContract.KeySemantics("device", List.of("entityKey"), new Identity("device-key"));
    var contract = new EventContract(new Identity("terminal-tail"), Set.of("tail"), Map.of(), key,
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), true), Set.of("GOOD"));
    var route = new EdgeSpec(new Identity("logical-edge"), new PortRef(new Identity("from"), new Identity("out")),
        new PortRef(new Identity("to"), new Identity("in")), contract);
    return new ExchangeSpec(new Identity("physical-edge"), route, new Identity("from-stage"), new Identity("to-stage"),
        new Identity("stage-out"), new Identity("stage-in"), Mode.FORWARD,
        new NodeRequirements.Partition(new Identity("devices"), key), new Identity("stable-order"));
  }

  private static String tail() {
    var record = new OutputRecord("tail", new TextValue("D1"), time(55), new ObjectValue(Map.of()),
        new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append());
    return new EventRecordJsonCodec().encode(new EventRecord(new Identity("tail"), record, Map.of()));
  }

  private static TimestampValue time(long seconds) { return new TimestampValue(seconds, 0); }
}
