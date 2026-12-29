package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.application.GraphRunPreparation;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.workbench.persistence.WorkbenchDataSources;
import io.gewu.platform.workbench.preview.persistence.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static org.junit.jupiter.api.Assertions.*;

/** 由 isolated_mysql.py 创建本次独占的工作台数据库，提交并发候选后更换连接池回读。 */
class TrialStoreIT {
  @TempDir Path root;

  static Properties connection(boolean reader) {
    var properties = new Properties();
    int port = Integer.parseInt(System.getenv("TRIAL_TEST_PORT"));
    properties.setProperty("jdbc.url", "jdbc:mysql://127.0.0.1:" + port + "/gewuworkbench?serverTimezone=UTC");
    properties.setProperty("jdbc.username", reader ? "trial_reader" : "trial");
    properties.setProperty("jdbc.password", System.getenv(reader ? "TRIAL_READER_PASSWORD" : "TRIAL_TEST_PASSWORD"));
    return properties;
  }

  @Test void originalReportSurvivesNewSessionAndRevisionChange() throws Exception {
    var properties = connection(false);
    var clock = Clock.systemUTC();
    var sample = script(true, true, true, true);
    var fixture = new TrialFixture(root, true, true, List.of(sample));
    var test = new TrialReplayIT();
    test.root = root;
    test.setup(fixture);
    String graph = GRAPH.graphId();
    TrialCatalog catalog;
    IsolatedTrials.Evidence original;
    try (var db = WorkbenchDataSources.create(properties, "trial-write")) {
      var sessions = new SqlSessionTemplate(GraphDraftPersistence.sessions(db));
      var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
      var mapper = sessions.getMapper(GraphDraftMapper.class);
      var store = new MyBatisTrialStore(mapper, sessions.getMapper(GraphIsolatedTrialMapper.class), tx, clock);
      var drafts = new MyBatisGraphDraftStore(mapper, tx, clock);
      var snapshot = fixture.draft;
      var row = new GraphRows.Draft(graph, ACTOR.tenantId(), ACTOR.orgId(), ACTOR.spaceId(), "1", snapshot.title(),
          snapshot.graphJson(), snapshot.editorStateJson(), snapshot.analysisJson(), snapshot.analysisState());
      tx.executeWithoutResult(status -> {
        assertEquals(1, mapper.insertGraph(row));
        assertEquals(1, mapper.insertSnapshot(row));
      });
      catalog = new TrialCatalog(root, new GraphRunPreparation(drafts, test.saves, test.references, null), drafts);
      var service = new IsolatedTrials(test.permissions, catalog, store, clock);
      var target = service.plan(AUTH, "plant", GRAPH).plan();
      var trial = new Trial(new RequestRef(Action.TRIAL, GRAPH, "original"), target, sample.sampleVersion(),
          sample.clockScriptId(), sample.expectationId(), "ISOLATED");

      var threads = Executors.newFixedThreadPool(2);
      try {
        var barrier = new CyclicBarrier(2);
        Callable<Report> submit = () -> {
          barrier.await(10, TimeUnit.SECONDS);
          return service.run(AUTH, "plant", graph, trial);
        };
        var left = threads.submit(submit);
        var right = threads.submit(submit);
        var report = left.get(20, TimeUnit.SECONDS);
        assertTrue(report.passed());
        assertEquals(report, right.get(20, TimeUnit.SECONDS));
        original = store.find(ACTOR, "original");
        assertEquals(report, original.report());
        assertEquals(sample.expected(), original.output().actual());
      } finally {
        threads.shutdownNow();
      }
      assertEquals("1", store.revision(ACTOR, graph));
      assertEquals(original, store.report(ACTOR, original.report().reportId()));
      assertEquals("SAVED", drafts.save(ACTOR, graph, "save", new Revision("1"),
          PreparedGraphSnapshot.empty("修改")).outcome());
      assertEquals("GRAPH_REVISION_CONFLICT",
          assertThrows(GraphException.class, () -> store.record(ACTOR, original)).code());
    }
    try (var db = WorkbenchDataSources.create(properties, "trial-read")) {
      var sessions = new SqlSessionTemplate(GraphDraftPersistence.sessions(db));
      var store = new MyBatisTrialStore(sessions.getMapper(GraphDraftMapper.class),
          sessions.getMapper(GraphIsolatedTrialMapper.class),
          new TransactionTemplate(new DataSourceTransactionManager(db)), clock);
      assertEquals("2", store.revision(ACTOR, graph));
      assertEquals(original, store.find(ACTOR, "original"));
      var other = new GraphActor("tenant","org","plant","other","service",Long.MAX_VALUE,true);
      assertNull(store.find(other, "original"));
      assertNull(store.report(other, original.report().reportId()));
      var service = new IsolatedTrials(test.permissions, catalog, store, clock);
      assertTrue(service.lookup(AUTH, "plant", "original").stale());
      assertEquals(original.report(), service.run(AUTH, "plant", graph, original.report().trial()));
      try (var connection = db.getConnection()) {
        System.out.println("MySQL " + connection.getMetaData().getDatabaseProductVersion()
            + " concurrent=2 reports=1 revision=1->2 stale=true crossActor=denied");
      }
    }
  }
}
