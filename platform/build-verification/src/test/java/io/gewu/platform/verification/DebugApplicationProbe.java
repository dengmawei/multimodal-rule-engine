package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.file.*;
import java.util.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import tools.jackson.databind.JsonNode;

/** 夹具只经真实工作台调用。两端地址及委托凭据隔离在本次测试的私有启动目录。 */
final class DebugApplicationProbe {
  private final int controlPort;
  private final String token = UUID.randomUUID().toString();
  private String debugger;
  private String metadataReader;

  void accounts(B1InstallationScenario identity) throws Exception {
    debugger = identity.addAccount("debug-operator",false,"READ,DEBUG_RUN,SAMPLE_RESULT_READ");
    metadataReader = identity.addAccount("debug-metadata",false,"READ,DEBUG_RUN");
  }

  DebugApplicationProbe() throws Exception { controlPort = port(); }

  void configureWorkbench(Properties settings) {
    settings.setProperty("gewu.debug-sessions.enabled", "true");
    settings.setProperty("gewu.debug-sessions.control-origin", "http://127.0.0.1:" + controlPort);
    settings.setProperty("gewu.debug-sessions.control-service-id", "");
    settings.setProperty("gewu.debug-sessions.service-token", token);
    settings.setProperty("gewu.debug-sessions.timeout-millis", "60000");
  }

  void configureControl(Properties settings) {
    settings.setProperty("server.port", Integer.toString(controlPort));
    settings.setProperty("gewu.debug-run.enabled", "true");
    settings.setProperty("gewu.debug-run.service-token", token);
    // 各验收部署使用不同的 Worker 与服务身份。后台清退限于同一夹具，重启沿用该组。
    settings.setProperty("gewu.debug-run.retirement-group", "workbench-it-"+token);
  }

  static void migrate() throws Exception {
    try (var connection = evidenceConnection()) {
      assertEquals("gewu_it",connection.getCatalog());
      try (var lock = connection.createStatement(); var acquired=lock.executeQuery(
          "SELECT GET_LOCK('gewu_it.debug_fixture_migration',60)")) {
        assertTrue(acquired.next()); assertEquals(1,acquired.getInt(1));
      }
      var runner = new ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      for (String file : List.of("workbench-service/src/main/resources/db/migration/V004__rule_debug_session.sql",
          "workbench-service/src/main/resources/db/migration/V005__rule_debug_node_plan.sql",
          "workbench-service/src/main/resources/db/migration/V006__rule_debug_dispatch_guard.sql",
          "control-service/src/main/resources/db/migration/V035__control_debug_session_binding.sql",
          "control-service/src/main/resources/db/migration/V036__task_debug_business_clock.sql")) {
        if (file.contains("V006__")) {
          try (var columns=connection.getMetaData().getColumns(connection.getCatalog(),null,"rule_debug_session","dispatch_started")) {
            if (columns.next()) continue;
          }
        }
        try (var reader = Files.newBufferedReader(SourcePolicy.root().resolve(file))) { runner.runScript(reader); }
      }
      try (var lock=connection.createStatement()) { lock.execute("SELECT RELEASE_LOCK('gewu_it.debug_fixture_migration')"); }
    }
  }

  /** 最后一个 END 刚被接管时点击取消，此时工作台还没有发起自然终结。每个设备提供一条真实样本。 */
  void verifyTwoLaneCancellation(PeriodApplicationsIT app, String workbench, B1InstallationScenario identity,
      String graph, String plan) throws Exception {
    var original = DebugIndustrialFixtures.grid();
    var members = new HashSet<String>();
    var steps = original.steps().stream().filter(step -> step.kind() == DebugFixture.Kind.INPUT_END
        || step.kind() == DebugFixture.Kind.DATA && members.add(step.partition())).toList();
    assertEquals(Set.of("D1","D2"), members);
    assertEquals(4, steps.size());
    var input = new DebugFixture(original.partitions(),original.rangeStartMillis(),original.rangeEndMillis(),
        original.initialClockMillis(),steps,List.of(),16);
    var proof = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp15/grid-end-cancel-" + UUID.randomUUID()));
    Files.writeString(proof.resolve("fixture.json"),WorkerPreparationCodec.write(input));
    var root = workbench + "/api/workbench/spaces/" + identity.space();
    var created = app.call("POST",root+"/debug-requests/"+UUID.randomUUID(),debugger,
        Map.of("graphId",graph,"graphRevision","1","planFingerprint",plan,"fixture",input),200);
    var url = root+"/debug-sessions/"+created.required("sessionId").asText();
    var trail = new ArrayList<JsonNode>();
    var view = created;
    try {
      for (int i=0;i<128 && view.required("driverCursor").asInt()<steps.size();i++) {
        view = app.call("POST",url+"/advance",debugger,Map.of("commandId",UUID.randomUUID().toString(),
            "expectedVersion",view.required("version").asLong()),200);
        trail.add(view);
      }
      assertEquals(steps.size(),view.required("driverCursor").asInt());
      assertNotEquals("COMPLETED",view.required("phase").asText());
      for (int i=0;i<128 && !"CANCELLED".equals(view.required("phase").asText());i++) {
        view = app.call("POST",url+"/cancel",debugger,Map.of("commandId",UUID.randomUUID().toString(),
            "expectedVersion",view.required("version").asLong()),200);
        trail.add(view);
      }
      assertEquals("CANCELLED",view.required("phase").asText());
      assertEquals("RELEASED",view.required("releaseState").asText());
      var report = app.call("GET",url+"/report",debugger,null,200);
      Files.writeString(proof.resolve("report.json"),report.toString());
      var evidence = report.required("evidence");
      assertEquals(4,evidence.required("admitted").asLong());
      assertEquals(4,evidence.required("settled").asLong());
      assertTrue(evidence.required("committedFrames").asLong()>0);
      assertEquals(evidence.required("committedFrames"),evidence.required("confirmedFrames"));
      assertEquals(0,evidence.required("heldReferences").asInt());
      assertEquals(7,evidence.required("releasedReferences").asInt());
    } finally {
      Files.writeString(proof.resolve("steps.json"),WorkerPreparationCodec.write(trail));
    }
  }

  void verify(PeriodApplicationsIT app, String workbench, B1InstallationScenario identity, String graph,
      String plan, String template, DebugFixture fixture, int expectedCount) throws Exception {
    var evidence = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp15/"
        + template + "-" + UUID.randomUUID()));
    Files.writeString(evidence.resolve("fixture.json"), WorkerPreparationCodec.write(fixture));
    var url = workbench + "/api/workbench/spaces/" + identity.space();
    String user = java.util.Objects.requireNonNull(debugger);
    String request = UUID.randomUUID().toString();
    var spec = Map.of("graphId", graph, "graphRevision","1","planFingerprint",plan,"fixture",fixture);
    var view = app.call("POST",url+"/debug-requests/"+request,user,spec,200);
    var original = app.call("POST",url+"/debug-requests/"+request,user,spec,200);
    assertEquals(view.required("sessionId"), original.required("sessionId"));
    assertEquals(fixture.digest().value(), view.required("fixtureDigest").asText());
    var base = url+"/debug-sessions/"+view.required("sessionId").asText();
    // 同组织可读取图；其它账户对该用户的固定样本无查看或控制权。
    app.call("GET",base,identity.userToken(),null,404);
    String metaRequest=UUID.randomUUID().toString();
    var meta=app.call("POST",url+"/debug-requests/"+metaRequest,metadataReader,spec,200);
    var metaBase=url+"/debug-sessions/"+meta.required("sessionId").asText();
    app.call("GET",metaBase+"/inputs",metadataReader,null,403);
    app.call("GET",metaBase+"/report",metadataReader,null,403);
    var cancelled=app.call("POST",metaBase+"/cancel",metadataReader,
        Map.of("commandId",UUID.randomUUID().toString(),"expectedVersion",0),200);
    assertEquals("CANCELLED",cancelled.required("phase").asText());
    assertEquals(view, app.call("GET",url+"/debug-requests/"+request,user,null,200));
    String scope = null;
    var trail = new ArrayList<JsonNode>();
    try {
      for (int round=0;round<512 && !view.required("phase").asText().equals("COMPLETED");round++) {
        var command = Map.of("commandId",UUID.randomUUID().toString(),"expectedVersion",view.required("version").asLong());
        view = app.call("POST",base+"/advance",user,command,200);
        if (round==0) assertEquals(view,app.call("POST",base+"/advance",user,command,200));
        if (view.hasNonNull("runScope")) {
          if (scope==null) scope=view.required("runScope").asText();
          assertEquals(scope,view.required("runScope").asText());
        }
        trail.add(view);
      }
    } catch (Exception | AssertionError failure) {
      // 保留失败断言；仅对本次拥有的会话按当前版本请求取消，记录真实释放或仍持有。
      try {
        var cleanup=app.call("GET",base,user,null,200);
        for(int attempt=0;attempt<16 && !"RELEASED".equals(cleanup.path("releaseState").asText());attempt++) {
          cleanup=app.call("POST",base+"/cancel",user,Map.of("commandId",UUID.randomUUID().toString(),
              "expectedVersion",cleanup.required("version").asLong()),200);
        }
        Files.writeString(evidence.resolve("failure-cleanup.json"),cleanup.toString());
      } catch (Exception | AssertionError unresolved) {
        failure.addSuppressed(unresolved);
      }
      throw failure;
    } finally {
      Files.writeString(evidence.resolve("steps.json"),WorkerPreparationCodec.write(trail));
    }
    assertEquals("COMPLETED",view.required("phase").asText(),view::toString);
    assertEquals("RELEASED",view.required("releaseState").asText());
    var report=app.call("GET",base+"/report",user,null,200);
    Files.writeString(evidence.resolve("report.json"),report.toString());
    assertEquals(expectedCount,report.required("totalEffects").asInt(),report::toString);
    assertEquals("PASSED",report.required("assertionStatus").asText(),report::toString);
    assertEquals("COMPLETE",report.required("captureCompleteness").asText());
    if (template.equals("meter") || template.equals("mode")) {
      assertEquals("PARTIAL",report.required("businessCompleteness").asText(),report::toString);
    }
    if (template.equals("grid")) {
      // 同一已保存修订另建范围，限制明细而保留计算。仅看到一条时不能宣称四个均值均已核验。
      var limited = new DebugFixture(fixture.partitions(),fixture.rangeStartMillis(),fixture.rangeEndMillis(),
          fixture.initialClockMillis(),fixture.steps(),fixture.expected(),1);
      var acceptance = app.call("POST",url+"/debug-requests/"+UUID.randomUUID(),user,
          Map.of("graphId",graph,"graphRevision","1","planFingerprint",plan,"fixture",limited),200);
      String limitedBase = url+"/debug-sessions/"+acceptance.required("sessionId").asText();
      for (int round=0;round<512 && !"COMPLETED".equals(acceptance.required("phase").asText());round++) {
        acceptance = app.call("POST",limitedBase+"/advance",user,Map.of("commandId",UUID.randomUUID().toString(),
            "expectedVersion",acceptance.required("version").asLong()),200);
      }
      assertEquals("COMPLETED",acceptance.required("phase").asText());
      assertNotEquals(scope,acceptance.required("runScope").asText());
      var summary=app.call("GET",limitedBase+"/report",user,null,200);
      Files.writeString(evidence.resolve("limited-report.json"),summary.toString());
      assertEquals(expectedCount,summary.required("totalEffects").asInt());
      assertEquals(1,summary.required("effects").size());
      assertTrue(summary.required("truncated").asBoolean());
      assertEquals("INCONCLUSIVE",summary.required("assertionStatus").asText());
    }
  }
}
