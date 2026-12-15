package io.gewu.platform.verification;

import static io.gewu.platform.verification.PeriodApplicationsIT.*;
import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.*;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

/** 真实安装和合法边界图沿用严格查询夹具。另一个不完整修订只贡献用户点选的计算节点。 */
class NodeSampleApplicationsIT {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  @Test @Timeout(value=15,unit=TimeUnit.MINUTES)
  void incompleteSavedRevisionRunsOnlyTheSelectedNodeThroughBoundPorts() throws Exception {
    new StrictAsyncApplicationsIT().verifyIsolatedNode();
  }

  static void verify(PeriodApplicationsIT app, B1InstallationScenario source, String otherDebugger, String boundaryGraph,
      Map<String,String> installed, GraphPlanningApplicationsIT.Browser browser, String pkg,String wb,
      Path privateRoot, Path evidence, Map<String,Object> facts) throws Exception {
    String base = wb+"/api/workbench/spaces/"+source.space(), user=source.userToken();
    var graph = app.call("POST",base+"/graphs",user,Map.of("requestId",UUID.randomUUID().toString(),"title","未完成的查表规则"),201)
        .required("graphId").asText();
    var selected = new HashMap<>(installed);
    selected.put("nodeId","selected-lookup");
    var other = new HashMap<>(installed);
    other.put("nodeId","not-selected");
    app.saveGraph(base+"/graphs/"+graph,user,facts,Map.of("saveId",UUID.randomUUID().toString(),"title","未完成的查表规则",
        "expectedRevision","0","graphJson",JSON.writeValueAsString(Map.of("nodes",List.of(selected,other),"edges",List.of())),
        "editorStateJson","{}"),true);
    var original = app.call("GET",base+"/graphs/"+graph+"/revisions/1/contract-report",user,null,200);
    var boundary = app.call("GET",base+"/graphs/"+boundaryGraph+"/revisions/1/contract-report",user,null,200);
    assertEquals("NO_PLAN",original.required("planEvidence").asText());
    assertEquals("FROZEN_PLAN",boundary.required("planEvidence").asText());
    assertEquals(2,original.required("bindings").size());
    var selection = Map.of("snapshotDigest",original.required("snapshotDigest").asText(),"boundaryGraphId",boundaryGraph,
        "boundaryRevision","1","boundarySnapshotDigest",boundary.required("snapshotDigest").asText(),"sourceNodeId","lookup-measurement-source",
        "sourcePort","out","inputPort","in","outputPort","out","sinkNodeId","lookup-area-capture","sinkPort","in");
    var data = new DebugFixture.Step("reading",DebugFixture.Kind.DATA,"devices",event("debug-node-reading","D42",1000,
        BigDecimal.ONE,"GOOD"),null,null,null);
    var response = new DebugFixture.Step("answer",DebugFixture.Kind.RELEASE_MOCK_RESPONSE,null,null,null,"reading","样本区");
    var mark = new DebugFixture.Step("mark",DebugFixture.Kind.WATERMARK,"devices",null,time(2500).instant().toEpochMilli(),null,null);
    var end = new DebugFixture.Step("end",DebugFixture.Kind.INPUT_END,"devices",null,null,null,null);
    String expectedArea = new io.gewu.platform.json.PublicValueJsonCodec()
        .encodeTagged(new io.gewu.platform.contracts.PublicValue.TextValue("样本区"));
    var fixture = new DebugFixture(List.of("devices"),0,time(5000).instant().toEpochMilli(),0L,List.of(data,response,mark,end),
        List.of(new DebugFixture.Expected("device-area-result","D42","area",expectedArea,1)),10);
    var browserFacts=evidence.resolve("browser-facts.json");
    var settings=new LinkedHashMap<String,Object>();
    settings.putAll(Map.of("graphId",graph,"graphRevision","1","selectedNodeId","selected-lookup",
        "nodeSample",selection,"fixture",fixture,"actions",List.of(Map.of("untilPhase","COMPLETED","maxAdvances",25)),
        "expectedReport",Map.of("execution","COMPLETED","assertionStatus","PASSED","totalEffects",1,"captureCompleteness","COMPLETE")));
    Files.writeString(evidence.resolve("fixture.json"),JSON.writeValueAsString(settings));
    settings.putAll(Map.of("managementOrigin",browser.managementOrigin(),"spaceId",source.space(),"userToken",user,"evidenceFile",browserFacts.toString()));
    Path privateConfig=privateRoot.resolve("node-browser.json");
    var proxy=new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(),browser.nginxPrefix(),browser.managementPort(),
        browser.pluginPort(),URI.create(wb).getPort(),URI.create(pkg).getPort(),browser.pluginOrigin());
    try {
      awaitHttp(HttpClient.newHttpClient(),browser.managementOrigin(),proxy);
      Files.writeString(privateConfig,JSON.writeValueAsString(settings));
      var ui=SourcePolicy.root().resolve("workbench-ui");
      var chrome=new ProcessBuilder(required("t07.node"),ui.resolve("tests/acceptance/debug-nginx-runner.mjs").toString(),
          privateConfig.toString()).directory(ui.toFile()).redirectErrorStream(true).redirectOutput(evidence.resolve("browser.log").toFile()).start();
      try {
        assertTrue(chrome.waitFor(360,TimeUnit.SECONDS));
        assertEquals(0,chrome.exitValue(),"查看 browser.log 与 browser-facts.json");
      } finally {stop(chrome);}
    } finally {
      Files.deleteIfExists(privateConfig);
      CatalogLifecycleNginxIT.stopNginx(proxy,browser.nginxBinary(),browser.nginxPrefix(),privateRoot);
    }
    var browserResult=JSON.readTree(Files.readString(browserFacts));
    assertTrue(browserResult.required("complete").asBoolean());
    String id=browserResult.required("sessionId").asText(), url=base+"/debug-sessions/"+id;
    app.call("GET",url,otherDebugger,null,404);
    var session=app.call("GET",url,user,null,200);
    assertEquals("selected-lookup",session.required("selectedNodeId").asText());
    assertFalse(session.hasNonNull("originalPlanFingerprint"));
    assertNotEquals(boundary.required("planFingerprint").asText(),session.required("planFingerprint").asText());
    var report=app.call("GET",url+"/report",user,null,200);
    assertEquals(session.required("runScope"),report.at("/session/runScope"));
    Files.writeString(evidence.resolve("report.json"),report.toString());
    try (var connection=evidenceConnection();var query=connection.prepareStatement(
        "SELECT payload_digest,plan_payload FROM rule_debug_node_plan WHERE session_id=?")) {
      query.setString(1,id);
      try(var rows=query.executeQuery()) {
        assertTrue(rows.next());
        var plan=ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(new PackageDigest(rows.getString(1)),rows.getString(2)));
        assertEquals(session.required("planFingerprint").asText(),plan.planFingerprint().value());
        assertEquals(Set.of("node-sample-source","selected-lookup","node-sample-capture"),plan.nodes().stream()
            .map(n->n.resolved().nodeId().value()).collect(java.util.stream.Collectors.toSet()));
        Files.writeString(evidence.resolve("node-frozen-plan.json"),rows.getString(2));
      }
    }
    facts.put("nodeSession",session);
    facts.put("parentContract",original);
    facts.put("boundaryContract",boundary);
  }
}
