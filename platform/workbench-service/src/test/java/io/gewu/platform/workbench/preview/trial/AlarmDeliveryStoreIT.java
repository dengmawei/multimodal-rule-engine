package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.workbench.persistence.WorkbenchDataSources;
import io.gewu.platform.workbench.preview.persistence.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.ACTOR;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.AUTH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实库持有草稿、意图、引用与隔离证据。只替代外部授权和目录，五个包与画布用例相同。 */
class AlarmDeliveryStoreIT {
  private static final String SPACE = "plant";
  private static final Clock CLOCK = Clock.systemUTC();
  @TempDir Path root;

  private record Session(GraphDraftStore drafts, GraphSaveStore saves, MyBatisTrialStore reports,
                         GraphWorkbenchService service, IsolatedTrials trials) {}
  private record Saved(PreparedGraphSnapshot snapshot, IsolatedTrials.Evidence evidence) {}

  private Session open(DataSource db, WindowTrialPackages packages, AlarmDeliveryIT.Directory directory,
                       HttpPackageGraphClient permissions) throws Exception {
    try (var connection = db.getConnection()) {
      assertEquals("8.0.46", connection.getMetaData().getDatabaseProductVersion());
    }
    var sessions = new SqlSessionTemplate(GraphDraftPersistence.sessions(db));
    var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
    var mapper = sessions.getMapper(GraphDraftMapper.class);
    var drafts = new MyBatisGraphDraftStore(mapper, tx, CLOCK);
    var saves = new MyBatisGraphSaveStore(sessions.getMapper(GraphSaveMapper.class), mapper, tx, CLOCK);
    var reports = new MyBatisTrialStore(mapper, sessions.getMapper(GraphIsolatedTrialMapper.class), tx, CLOCK);
    var preparation = new GraphRunPreparation(drafts, saves, packages, null);
    var service = directory.workbench(packages, drafts, saves, preparation);
    var catalog = new TrialCatalog(root, preparation, drafts, Optional.of(service));
    return new Session(drafts, saves, reports, service, new IsolatedTrials(permissions, catalog, reports, CLOCK));
  }

  /** 从工作台表单生成两版，目标摘要只来自工作台。试算目录在提交完成后按实际原图安装。 */
  private Saved saveAndReplay(Session session, AlarmDeliveryIT.Directory directory, String graph, int revision)
      throws Exception {
    var request = (ObjectNode) directory.data.request().deepCopy();
    request.put("saveId", "save-alarm-" + revision).put("expectedRevision", Integer.toString(revision - 1));
    if (revision == 2) request.putObject("alarmTarget").put("id", "alarms").put("bindingRevision", "8");
    var form = session.service().applyForm(AUTH, SPACE, graph, request);
    assertTrue(form.diagnostics().isEmpty());
    var edit = form.edit();
    var draft = input(edit.saveId(), edit.expectedRevision(), edit.title(), edit.graphJson(), edit.editorStateJson());
    var receipt = session.service().save(AUTH, SPACE, graph, draft);
    assertEquals("COMMITTED", receipt.phase());
    assertEquals(Integer.toString(revision), receipt.resultRevision());
    var ref = new GraphRef(SPACE, graph, receipt.resultRevision());
    var snapshot = session.drafts().snapshot(ACTOR, graph, new Revision(ref.graphRevision()));
    assertEquals("PARTIAL", snapshot.analysisState());
    assertEquals(edit.graphJson(), snapshot.graphJson());
    assertEquals(edit.editorStateJson(), snapshot.editorStateJson());
    var proof = read(snapshot.analysisJson());
    assertNotEquals(string(proof, "alarmTrialFingerprint"), string(proof, "alarmPublicationFingerprint"));

    var script = AlarmFormTrialIT.interruption();
    AlarmDeliveryIT.install(root, ref, snapshot, directory.data.snapshot().ref().contentDigest().value(), script);
    var plan = session.trials().plan(AUTH, SPACE, ref).plan();
    assertNotEquals(string(proof, "alarmPublicationFingerprint"), plan.planFingerprint());
    var id = "trial-alarm-" + revision;
    var trial = new Trial(new RequestRef(Action.TRIAL, ref, id), plan, script.sampleVersion(),
        script.clockScriptId(), script.expectationId(), "ISOLATED");
    var report = session.trials().run(AUTH, SPACE, graph, trial);
    assertTrue(report.passed());
    var evidence = session.reports().find(ACTOR, id);
    assertEquals(report, evidence.report());
    assertEquals(script.expected(), evidence.output().actual());
    assertEquals(5, evidence.output().records().size());
    assertEquals(PackageDigest.ofBytes(write(script).getBytes(UTF_8)).value(), evidence.scriptDigest());
    assertEquals(snapshot, session.drafts().get(ACTOR, graph).snapshot());
    return new Saved(snapshot, evidence);
  }

  private void verifyStored(Session reader, Saved saved) {
    var evidence = saved.evidence();
    var report = evidence.report();
    var request = report.trial().request();
    var graph = request.base().graphId();
    var revision = new Revision(request.base().graphRevision());
    var snapshot = reader.drafts().snapshot(ACTOR, graph, revision);
    assertEquals(saved.snapshot(), snapshot);
    assertEquals(snapshot.graphJson(), reader.service().revision(AUTH, SPACE, graph, revision).graphJson());
    var intent = reader.saves().committedForRevision(ACTOR, graph, revision);
    assertEquals("COMMITTED", intent.phase());
    assertEquals(snapshot, intent.prepared());
    var references = reader.saves().references(intent.operationId(), ACTOR.serviceActor());
    assertEquals(5, references.size());
    assertTrue(references.stream().allMatch(r -> "ACQUIRED".equals(r.state())));
    assertEquals(evidence, reader.reports().find(ACTOR, request.requestId()));
    assertEquals(evidence, reader.reports().report(ACTOR, report.reportId()));
    var other = new GraphActor("tenant", "org", SPACE, "other", "service", Long.MAX_VALUE, true);
    assertNull(reader.reports().find(other, request.requestId()));
    assertNull(reader.reports().report(other, report.reportId()));
  }

  @Test void originalDeliveryAndReportSurviveReadOnlyPool() throws Exception {
    try (var packages = WindowTrialPackages.alarm(root)) {
      var directory = new AlarmDeliveryIT.Directory(packages);
      var permissions = mock(HttpPackageGraphClient.class);
      when(permissions.authorizeDebug(AUTH, SPACE, true)).thenReturn(ACTOR);
      String graph;
      Saved audit, directed;
      var writer = WorkbenchDataSources.create(TrialStoreIT.connection(false), "alarm-write");
      try (writer) {
        var session = open(writer, packages, directory, permissions);
        graph = session.service().create(AUTH, SPACE, "create-alarm", "机组告警").graphId();
        audit = saveAndReplay(session, directory, graph, 1);
        directed = saveAndReplay(session, directory, graph, 2);
        assertNotEquals(audit.evidence().report().reportId(), directed.evidence().report().reportId());
        assertNotEquals(audit.evidence().output().namespace(), directed.evidence().output().namespace());
      }
      assertTrue(writer.isClosed());
      var protectedBefore = Map.copyOf(packages.held);
      assertEquals(5, protectedBefore.size());

      // 换为只具 SELECT 权限的独立账号，重新装配所有存储和服务。同号重试若尝试写库即失败。
      try (var db = WorkbenchDataSources.create(TrialStoreIT.connection(true), "alarm-read")) {
        var reader = open(db, packages, directory, permissions);
        verifyStored(reader, audit);
        verifyStored(reader, directed);
        var head = reader.service().get(AUTH, SPACE, graph);
        assertEquals("2", head.revision());
        assertEquals(directed.snapshot().graphJson(), head.graphJson());
        assertEquals(directed.snapshot().editorStateJson(), head.editorStateJson());
        var original = (ObjectNode) read(head.graphJson());
        var target = original.remove("alarmDelivery");
        assertEquals("alarms", string(target, "targetId"));
        assertEquals("8", string(target, "bindingRevision"));
        assertEquals(string(target, "resourceDigest"), input("verify", "2", head.title(), head.graphJson(),
            head.editorStateJson()).alarmDelivery().resourceDigest().value());
        assertEquals(audit.snapshot().graphJson(), write(original));
        assertEquals(4, original.path("edges").size());
        assertEquals("count", original.at("/terminals/0/nodeId").asString());
        assertEquals("DISCARD_AUDITED", original.at("/terminals/0/mode").asString());
        assertTrue(original.path("edges").valueStream().anyMatch(e -> "sustained-alarm".equals(e.at("/from/nodeId").asString())
            && "mapping".equals(e.at("/to/nodeId").asString())));
        assertTrue(reader.trials().lookup(AUTH, SPACE, "trial-alarm-1").stale());
        var evidence = directed.evidence();
        var trial = evidence.report().trial();
        var id = trial.request().requestId();
        assertEquals(evidence.report(), reader.trials().run(AUTH, SPACE, graph, trial));
        var detail = reader.trials().lookup(AUTH, SPACE, id);
        assertFalse(detail.stale());
        assertEquals(evidence.output(), detail.output());
        assertEquals(evidence.report(), detail.report());

        // 旧证据仍由数据库留存。当前授权、资源摘要和脚本任一失配时不得通过服务返回旧结果。
        var approved = directory.outputs.getAndSet("[]");
        assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class,
            () -> reader.trials().lookup(AUTH, SPACE, id)).code());
        directory.outputs.set(AlarmDeliveryIT.directory("8", List.of("P102", "P101")));
        assertEquals("SCENARIO_TRIAL_PLAN_CHANGED", assertThrows(GraphException.class,
            () -> reader.trials().run(AUTH, SPACE, graph, trial)).code());
        directory.outputs.set(approved);
        var file = root.resolve(TrialCatalog.file(ACTOR, trial.plan().graph()));
        var material = (ObjectNode) read(Files.readString(file));
        ((ObjectNode) material.at("/scripts/0")).put("expectedThrough", 3600001);
        Files.writeString(file, write(material));
        assertEquals("TRIAL_PLAN_MISMATCH", assertThrows(GraphException.class,
            () -> reader.trials().lookup(AUTH, SPACE, id)).code());
        assertEquals("TRIAL_PLAN_MISMATCH", assertThrows(GraphException.class,
            () -> reader.trials().run(AUTH, SPACE, graph, trial)).code());
        when(permissions.authorizeDebug(AUTH, SPACE, true)).thenThrow(new GraphException("ACCESS_DENIED", 403));
        assertEquals(403, assertThrows(GraphException.class, () -> reader.trials().lookup(AUTH, SPACE, id)).status());
        assertEquals(evidence, reader.reports().find(ACTOR, id));
        assertEquals(directed.snapshot(), reader.drafts().get(ACTOR, graph).snapshot());
        assertEquals(protectedBefore, packages.held);
      }
    }
  }
}
