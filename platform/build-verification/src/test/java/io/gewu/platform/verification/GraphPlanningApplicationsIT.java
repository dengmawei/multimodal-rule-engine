package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.sdk.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.sql.Connection;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import tools.jackson.databind.node.ObjectNode;

class GraphPlanningApplicationsIT {
  private final tools.jackson.databind.json.JsonMapper json = tools.jackson.databind.json.JsonMapper.builder().build();

  // 四服务重启与浏览器各自有等待上限，合流场景需要容纳这些真实阶段串行运行。
  @Test @Timeout(480)
  void realInstalledPackageResolvesSourceToSinkThroughTheWorkbenchClient() throws Exception {
    String suffix = UUID.randomUUID().toString();
    Path root = Files.createTempDirectory("gewu-graph-planning-");
    Path evidence = Files.createDirectories(SourcePolicy.root().resolve("evidence/wp02/planning-applications-" + suffix));
    boolean workerEnabled = Boolean.getBoolean("wp03.worker");
    boolean statistics=Boolean.getBoolean("wp05.state");
    boolean configurationGuard=Boolean.getBoolean("wp08.configurationGuard");
    boolean capabilityDenial=Boolean.getBoolean("wp08.capabilityDenial");
    boolean multipleEffects=Boolean.getBoolean("wp08.multipleEffects");
    boolean typedTemperature=Boolean.getBoolean("wp02.typedTemperature");
    String requiredCapability=System.getProperty("wp08.requiredCapability","BUSINESS_COVERAGE_V1");
    String profileVariant=System.getProperty("wp08.executionProfileRejection");
    var rejectedRequirement=profileVariant==null ? null : RejectedRequirement.valueOf(profileVariant);
    if (statistics) assertTrue(workerEnabled,"E-STAT requires the actual Worker");
    if (typedTemperature)
      assertFalse(workerEnabled || configurationGuard || rejectedRequirement!=null || Boolean.getBoolean("wp02.browser"),
          "字段契约联验使用真实包解析与图保存，无需启动 Worker 或浏览器");
    if(multipleEffects)
      assertTrue(workerEnabled && !statistics && !capabilityDenial && rejectedRequirement==null
          && Boolean.getBoolean("wp07.delivery") && Boolean.getBoolean("wp08.ingressGap")
          && Boolean.getBoolean("wp08.telemetryPressure") && !Boolean.getBoolean("wp08.sourceMaterialRecovery")
          && !Boolean.getBoolean("wp08.commitReceiptLoss"),"多个结果须在真实输入接管、遥测拥塞和目标确认链路联验");
    if (capabilityDenial) {
      assertTrue(workerEnabled && !statistics && !Boolean.getBoolean("wp02.browser")
          && !Boolean.getBoolean("wp08.hotInstall") && !Boolean.getBoolean("wp08.scopeIsolation"));
      assertEquals(Diagnostic.Phase.DEPLOYMENT,ManifestCapabilityRegistry.stages().get(requiredCapability));
    }
    if (rejectedRequirement!=null) {
      assertTrue(workerEnabled && !capabilityDenial && !statistics && !Boolean.getBoolean("wp02.browser")
          && !Boolean.getBoolean("wp08.hotInstall") && !Boolean.getBoolean("wp08.scopeIsolation"));
    }
    String fixtureName=typedTemperature ? "wp02-typed-temperature-package.zip" :
        rejectedRequirement!=null ? rejectedRequirement.fixture :
        multipleEffects ? "wp08-worker-multiple-effects-package.zip" :
        statistics ? "wp05-device-statistics-package.zip" :
        workerEnabled ? "wp03-worker-sample-package.zip" : "wp02-graph-planning-package.zip";
    var fixture = Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/"+fixtureName));
    var builtPackage=capabilityDenial ? B1InstallationScenario.requireCapability(fixture,requiredCapability) : fixture;
    boolean scopeBrowser=Boolean.getBoolean("wp08.scopeBrowser");
    boolean sessionBrowser=Boolean.getBoolean("workbench.sessionBrowser");
    var browser = Boolean.getBoolean("wp02.browser") || scopeBrowser || sessionBrowser ? browserOrigins(root,builtPackage) : null;
    var business = new B1InstallationScenario(root, evidence, suffix, browser == null ? builtPackage : browser.packaged());
    boolean hotInstall=Boolean.getBoolean("wp08.hotInstall");
    if(hotInstall) assertTrue(workerEnabled && !statistics && !Boolean.getBoolean("wp07.delivery")
        && !Boolean.getBoolean("wp08.ingressGap") && System.getProperty("wp04.termination")==null,
        "hot installation requires the original live T0 capture path");
    var replacement=hotInstall ? business.trustReplacement(Files.createDirectory(evidence.resolve("replacement-package")),
        Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/wp08-worker-replacement-package.zip"))) : null;
    business.enableGraphEditing();
    boolean runControl = workerEnabled || Boolean.getBoolean("wp03.control");
    boolean auditProjection=Boolean.getBoolean("wp08.auditProjection");
    if (auditProjection) assertTrue(runControl && !workerEnabled && !statistics && !capabilityDenial
        && rejectedRequirement==null && browser==null);
    String controlToken = null;
    String workerToken = null;
    if (runControl) {
      business.enableRunControl();
      controlToken = business.addAccount("control-runtime",true,"DELEGATE,RUN_CONTROL");
      if (workerEnabled) workerToken = business.addAccount("sample-worker",true,"RUN_MATERIAL_READ");
    }
    String reader = business.addReadOnlyAccount();
    boolean spaceIsolation=Boolean.getBoolean("wp08.scopeIsolation");
    boolean runtimeObservers=Boolean.getBoolean("wp08.runtimeObservers");
    assertTrue(!runtimeObservers || spaceIsolation,"运行概况授权联验需要两个隔离空间");
    String observer=runtimeObservers ? business.addAccount("run-observer",false,"READ,RUN_VIEW") : null;
    boolean resultReaders=Boolean.getBoolean("wp08.resultReaders");
    assertTrue(!resultReaders || runtimeObservers,"样本载荷授权联验需复用真实双组织及运行概况");
    var resultAccess=resultReaders ? new ControlStartScenario.ResultReaders(
        business.addAccount("sample-result-user",false,"READ,SAMPLE_RESULT_READ"),
        business.addAccount("sample-control-user",false,"READ,RUN_START")) : null;
    if (scopeBrowser) assertTrue(spaceIsolation && !Boolean.getBoolean("wp02.browser"),
        "scope browser requires the two-space statistics acceptance");
    if (spaceIsolation) assertTrue(statistics && !hotInstall && !Boolean.getBoolean("wp06.takeover")
        && !Boolean.getBoolean("wp07.delivery") && !Boolean.getBoolean("wp07.checkpoint"),
        "two-space verification uses the same Worker and the bounded statistics path");
    if (sessionBrowser) assertFalse(runControl || scopeBrowser || Boolean.getBoolean("wp02.browser"));
    var peer=sessionBrowser ? business.isolatePeer(Files.createDirectory(evidence.resolve("peer-package")),suffix,
        List.of(business.serviceActor())) : spaceIsolation || auditProjection ? business.isolatePeer(Files.createDirectory(evidence.resolve("peer-package")),suffix,
        auditProjection ? List.of(business.serviceActor(),"control-runtime")
            : List.of(business.serviceActor(),"control-runtime","sample-worker")) : null;

    String sharedReader=sessionBrowser ? business.addSharedReader(peer) : null;
    var pkg = base(0);
    business.configure(pkg);
    pkg.setProperty("gewu.graph-references.enabled","true");
    if (runControl) pkg.setProperty("gewu.run-references.enabled","true");
    if (workerEnabled) {
      pkg.setProperty("gewu.run-materials.enabled","true");
      pkg.setProperty("gewu.run-materials.workspace",Files.createDirectory(root.resolve("run-materials")).toString());
    }
    pkg.setProperty("gewu.package-planning.enabled","true");
    pkg.setProperty("gewu.package-planning.rpc-enabled","true");
    pkg.setProperty("gewu.package-planning.rpc-workspace",Files.createDirectory(root.resolve("planning-scratch")).toString());
    pkg.setProperty("gewu.package-planning.runtime-file",planningRuntime(root).toString());

    var workbench = base(rejectedRequirement==null ? 0 : port());
    if (Boolean.getBoolean("wp06.diagnostics")) {
      String resolver="logging.level.org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver";
      pkg.setProperty(resolver,"DEBUG");
      workbench.setProperty(resolver,"DEBUG");
    }
    workbench.setProperty("gewu.t02.proxy-enabled","true");
    workbench.setProperty("gewu.t05.proxy-enabled","true");
    var graph = new Properties();
    graph.setProperty("connections.file",Objects.requireNonNull(System.getProperty("t02.connections")));
    graph.setProperty("service.actor",business.serviceActor());
    var graphFile = save(root.resolve("graph.properties"),graph);
    var profile = root.resolve("graph-planning-profile.json");
    String originalProfile=profile(business.space(),business.digest(),replacement==null ? null : replacement.digest(),peer);
    Files.writeString(profile,rejectedRequirement==null ? originalProfile
        : profileForRejection(originalProfile,rejectedRequirement,false));
    workbench.setProperty("gewu.graph-saves.enabled","true");
    workbench.setProperty("gewu.graph-saves.runtime-file",graphFile.toString());
    workbench.setProperty("gewu.graph-planning.enabled","true");
    workbench.setProperty("gewu.graph-workbench.enabled","true");
    workbench.setProperty("gewu.graph-workbench.profile-file",profile.toString());
    String bridgeToken = UUID.randomUUID().toString();
    if (runControl) {
      workbench.setProperty("gewu.run-preparation.enabled","true");
      workbench.setProperty("gewu.run-preparation.control-token",bridgeToken);
    }
    if (browser != null) {
      preparePreviewSchema();
      configurePreview(root,browser,business,pkg,workbench);
    }

    applyPlanningMigration();
    if (runControl) ControlStartScenario.migrate();
    var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    var processes = new ArrayList<Process>();
    var facts = new LinkedHashMap<String,Object>();
    boolean complete = false;
    try {
      var p = start("package-service",root,evidence,pkg);
      processes.add(p);
      String packageOrigin = awaitOrigin("package-service",p,evidence);
      awaitHttp(http,packageOrigin,p);
      var proxy = new Properties();
      proxy.setProperty("package-service-url", packageOrigin);
      proxy.setProperty("service-bearer", business.serviceToken());
      var proxyFile = save(root.resolve("proxy.properties"), proxy);
      workbench.setProperty("gewu.t02.proxy-file",proxyFile.toString());
      var w = start("workbench-service",root,evidence,workbench);
      processes.add(w);
      String workbenchOrigin = awaitOrigin("workbench-service",w,evidence);
      awaitHttp(http,workbenchOrigin,w);
      business.install(http,workbenchOrigin,facts);
      business.verifyPersistentFacts(facts);
      var uri = URI.create(packageOrigin + "/api/t05/spaces/" + business.space() + "/catalog/" + business.digest());
      var lookup=HttpRequest.newBuilder(uri).header("Authorization","Bearer " + business.userToken()).GET().build();
      var catalog=http.send(lookup,HttpResponse.BodyHandlers.ofString());
      if (catalog.statusCode()==503 && "PERSISTENCE_RESULT_UNKNOWN".equals(json.readTree(catalog.body()).path("code").asText())) {
        // 原目录查证只读。重试同一空间与精确摘要，保留后续目录代次断言。
        catalog=http.send(lookup,HttpResponse.BodyHandlers.ofString());
      }
      assertEquals(200,catalog.statusCode());
      long generation = Long.parseLong(json.readTree(catalog.body()).path("catalogGeneration").asText());
      assertTrue(generation >= 0);
      ControlStartScenario control = runControl ? new ControlStartScenario(http,root,evidence,business,reader,
          packageOrigin,workbenchOrigin,bridgeToken,controlToken,workerToken,processes) : null;
      Map<String,Object> workbenchProof;
        if (sessionBrowser) {
          // 框架验证只启动包、工作台与双源代理。两份同名规则由原服务分别保存和鉴权。
          var left=createFixedGraph(http,workbenchOrigin,business,Long.toString(generation),false,"审计对照空间");
          var second=new LinkedHashMap<String,Object>();
          peer.install(http,workbenchOrigin,second);
          peer.verifyPersistentFacts(second);
          var right=preparePeerGraph(http,workbenchOrigin,business,peer,left.graph(),false);
          // 隔离身份文件只在包服务启动时装载。保持浏览器和工作台存活，原端口重启相同制品。
          var change = new AccessChange(sharedReader, () -> {
            stop(p);
            business.revokePeerRead();
            pkg.setProperty("server.port",Integer.toString(URI.create(packageOrigin).getPort()));
            var restarted=start("package-service",root,evidence,pkg);
            processes.add(restarted);
            awaitHttp(http,packageOrigin,restarted);
          });
          facts.put("browserRoles",runScopeBrowser(root,evidence,http,browser,business,peer,reader,
              packageOrigin,workbenchOrigin,left.graph(),right.graph(),change));
          facts.put("complete",true);
          complete=true;
          return;
        }
      try (control) {
        if (typedTemperature) {
          facts.put("typedTemperature",verifyTemperatureContract(http,workbenchOrigin,business,Long.toString(generation)));
          facts.put("complete",true);
          complete=true;
          return;
        }
        if (configurationGuard) {
          facts.put("configurationSaveGuard",verifyConfigurationSaveGuard(http,workbenchOrigin,business,Long.toString(generation)));
          facts.put("complete",true);
          complete=true;
          return;
        }
        if (auditProjection) {
          var fixed=createFixedGraph(http,workbenchOrigin,business,Long.toString(generation),false,"审计补投验收");
          var peerEvidence=new LinkedHashMap<String,Object>();
          peer.install(http,workbenchOrigin,peerEvidence);
          peer.verifyPersistentFacts(peerEvidence);
          facts.put("peerPackage",peerEvidence);
          var other=preparePeerGraph(http,workbenchOrigin,business,peer,fixed.graph(),false);
          facts.put("auditProjection",control.verifyScopedAuditProjection(peer,fixed.graph(),fixed.fingerprint(),
              other.graph(),other.fingerprint()));
          facts.put("complete",true);
          complete=true;
          return;
        }
        if (rejectedRequirement!=null) {
          String graphPath=saveGraph(http,workbenchOrigin,business,Long.toString(generation),false,"受限画像");
          var view=json.readTree(expect(workspaceCall(http,graphPath,business.userToken(),null),200)).path("analysis");
          assertEquals("INVALID",view.path("status").asText());
          assertTrue(view.path("plan").isMissingNode() || view.path("plan").isNull());
          var errors=new LinkedHashMap<String,String>();
          view.path("diagnostics").forEach(issue -> {
            assertEquals("NODE_EXECUTION_PROFILE_UNSUPPORTED",issue.path("code").asText(),issue.toString());
            errors.put(issue.required("nodeId").asText(),issue.path("code").asText());
          });
          assertEquals(rejectedRequirement.rejectedNodes,errors.keySet());
          String rejectedGraph=graphPath.substring(graphPath.lastIndexOf('/')+1);
          var stored=readStoredAnalysis(rejectedGraph);
          assertTrue(stored.path("execution").isMissingNode() || stored.path("execution").isNull());

          // 仅扩大本轮隔离 Planner 画像。实际运行画像和 Worker 保持原能力，重新规划仍须经过正式保存链路。
          stop(w);
          assertFalse(w.isAlive());
          Files.writeString(profile,profileForRejection(originalProfile,rejectedRequirement,true));
          var expanded=start("workbench-service",root,evidence,workbench);
          processes.add(expanded);
          assertEquals(workbenchOrigin,awaitOrigin("workbench-service",expanded,evidence));
          awaitHttp(http,workbenchOrigin,expanded);
          var fixed=createFixedGraph(http,workbenchOrigin,business,Long.toString(generation),false,"固定计划执行拒绝");
          var plan=readFixedGraph(fixed.graph());
          assertEquals(fixed.fingerprint(),plan.planFingerprint().value());
          rejectedRequirement.checkPlan(plan);
          facts.put("planningDenial",Map.of("graph",rejectedGraph,"nodeReasons",errors,"fixedPlanPresent",false));
          facts.put("deployment",control.verifyCapabilityDenial(fixed.graph(),fixed.fingerprint(),rejectedRequirement.name()));
          assertEquals(0,readCount(business.space(),true));
          facts.put("complete",true);
          complete=true;
          return;
        }
        if (capabilityDenial) {
          var fixed=createFixedGraph(http,workbenchOrigin,business,Long.toString(generation),false,"部署能力准入");
          var plan=readFixedGraph(fixed.graph());
          assertEquals(fixed.fingerprint(),plan.planFingerprint().value());
          assertTrue(plan.nodes().stream().allMatch(node ->
              node.resolved().requiredCapabilities().contains(requiredCapability)));
          facts.put("deployment",control.verifyCapabilityDenial(fixed.graph(),fixed.fingerprint(),requiredCapability));
          assertEquals(0,readCount(business.space(),true));
          facts.put("complete",true);
          complete=true;
          return;
        }
        workbenchProof = workspace(http,workbenchOrigin,business,reader,generation,graphFile,proxyFile,control);
        if (peer!=null) {
          var second=new LinkedHashMap<String,Object>();
          facts.put("peerPackage",second);
          peer.install(http,workbenchOrigin,second);
          peer.verifyPersistentFacts(second);
          var peerGraph=preparePeerGraph(http,workbenchOrigin,business,peer,workbenchProof.get("graphId").toString(),true);
          facts.put("crossSpace",control.verifySpaceIsolation(peer,peerGraph.graph(),peerGraph.fingerprint(),observer,resultAccess));
          if (scopeBrowser) facts.put("browserRoles",runScopeBrowser(root,evidence,http,browser,business,peer,reader,
              packageOrigin,workbenchOrigin,workbenchProof.get("graphId").toString(),peerGraph.graph(),null));
        } else if (control!=null) {
          var replacementBinding=new LinkedHashMap<String,Object>();
          facts.put("controlStart",control.afterGraphChange(replacement==null ? null : () -> {
            replacementBinding.putAll(installAndBindReplacement(http,workbenchOrigin,business,generation,replacement));
            return replacementBinding;
          }));
          if (replacement!=null) facts.put("replacementRun",control.verifyReplacementExecution(
              replacementBinding.get("newGraph").toString(),replacementBinding.get("newPlanFingerprint").toString()));
        }
      }
      facts.put("publicWorkspace",workbenchProof);
      if (statistics) {
        assertEquals(0,readCount(business.space(),true));
        if (peer!=null) assertEquals(0,readCount(peer.space(),true));
        facts.put("complete",true);
        complete=true;
        return;
      }
      var target = URI.create(packageOrigin + "/internal/package-planning/spaces/" + business.space() + "/nodes");
      var node = node(business,generation,"℃");
      var discoveryRequest = new Request(attempt(),PlanningWire.Phase.DISCOVER,node,null,null);
      // 连续取证复用自动提交的只读连接，每条查询仍读取当时已提交的数量。
      try (var evidenceRead=evidenceConnection()) {
        evidenceRead.setReadOnly(true);
        int before=readCount(evidenceRead,business.space(),false);
        assertEquals(403,post(http,target,reader,business.serviceToken(),discoveryRequest).statusCode());
        assertEquals(403,post(http,target,business.userToken(),null,discoveryRequest).statusCode());
        assertEquals(before,readCount(evidenceRead,business.space(),false));
        facts.put("delegatedWriteDeniedBeforeRead",true);

        var discovery=reply(post(http,target,business.userToken(),business.serviceToken(),discoveryRequest),discoveryRequest);
        assertEquals("OK",discovery.code());
        var changed=new Request(attempt(),PlanningWire.Phase.RESOLVE,node(business,generation,"℉"),
            discovery.discoveryDigest(),new InputContracts(Map.of()));
        assertEquals("PLANNING_DISCOVERY_CHANGED",
            reply(post(http,target,business.userToken(),business.serviceToken(),changed),changed).code());
        facts.put("changedFrozenResourceRejected",true);

        var proof=probe(graphFile,proxyFile,business,generation);
        assertEquals(facts.get("attempt"),proof.get("attempt"));
        facts.put("workbenchPlanning",proof);
        assertEquals(before+10,readCount(evidenceRead,business.space(),false));
        assertEquals(0,readCount(evidenceRead,business.space(),true));
        facts.put("actualReadsReleased",10);
      }
      if (browser != null)
        facts.put("browser",runBrowser(root,evidence,http,browser,business,packageOrigin,workbenchOrigin,workbenchProof));
      facts.put("complete",true);
      complete = true;
    } finally {
      for (var child : processes) stop(child);
      Files.writeString(evidence.resolve("facts.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(facts));
      if (complete && business.mayRemovePrivateRoot() && (peer==null || peer.mayRemovePrivateRoot())) {
        var resolved = root.toRealPath();
        assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(),resolved.getParent());
        assertTrue(resolved.getFileName().toString().startsWith("gewu-graph-planning-"));
        try (var paths = Files.walk(resolved)) {
          for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
      } else Files.writeString(evidence.resolve("retained-private-root.txt"),root.toString());
    }
  }

  private record SavedGraph(String graph,String fingerprint) {}

  private enum RejectedRequirement {
    STRICT_ASYNC("wp08-strict-async-package.zip",Set.of("clean-a","clean-b")),
    UPSERT("wp08-upsert-package.zip",Set.of("source","clean-a","clean-b"));

    final String fixture;
    final Set<String> rejectedNodes;

    RejectedRequirement(String fixture,Set<String> rejectedNodes) {
      this.fixture=fixture;
      this.rejectedNodes=rejectedNodes;
    }

    void checkPlan(io.gewu.platform.plan.ExecutionPlan plan) {
      if (this==STRICT_ASYNC) {
        var strict=new HashSet<String>();
        plan.nodes().stream().map(node -> node.resolved())
            .filter(node -> node.requirements().asyncMode()==NodeRequirements.AsyncMode.STRICT)
            .forEach(node -> strict.add(node.nodeId().value()));
        assertEquals(rejectedNodes,strict);
        assertEquals(2,plan.stages().stream().filter(stage ->
            stage.demands().asyncMode()==NodeRequirements.AsyncMode.STRICT && stage.nodeIds().size()==1).count());
        return;
      }
      var updates=new HashSet<String>();
      plan.nodes().stream().map(node -> node.resolved()).filter(node -> !node.outputContracts().isEmpty()).forEach(node -> {
        updates.add(node.nodeId().value());
        assertEquals(Set.of(EventContract.ChangeMode.UPSERT),node.requirements().outputChanges());
        var changes=node.outputContracts().get("out").changeSemantics();
        assertEquals(Set.of(EventContract.ChangeMode.UPSERT),changes.modes());
        assertEquals(List.of("count"),changes.resultKeyFields());
      });
      assertEquals(rejectedNodes,updates);
    }
  }

  private String profileForRejection(String existing,RejectedRequirement rejection,boolean allowPlanning) throws Exception {
    var profile=(tools.jackson.databind.node.ObjectNode)json.readTree(existing);
    if (rejection==RejectedRequirement.UPSERT) {
      // 两份画像均识别发布配置。第一个只在变化语义维度拒绝 UPSERT。
      profile.putArray("publication").add("append").add("upsert");
      if (allowPlanning) profile.putArray("changes").add("APPEND").add("UPSERT");
    } else if (allowPlanning) {
      profile.putArray("asyncModes").add("NONE").add("STRICT");
    }
    return json.writeValueAsString(profile);
  }

  private SavedGraph preparePeerGraph(HttpClient http,String origin,B1InstallationScenario original,
      B1InstallationScenario peer,String originalGraph,boolean statistics) throws Exception {
    String prefix=origin+"/api/workbench/spaces/";
    var catalog=origin+"/api/t05/spaces/"+peer.space()+"/catalog/"+peer.digest();
    var entry=json.readTree(expect(workspaceCall(http,catalog,peer.userToken(),null),200));
    assertEquals(403,workspaceCall(http,catalog,original.userToken(),null).statusCode());
    assertEquals(original.digest(),entry.path("packageDigest").asText());
    String generation=entry.required("catalogGeneration").asText();
    var peerGraph=createFixedGraph(http,origin,peer,generation,statistics,statistics ? "双空间统计" : "审计对照空间");
    assertEquals(403,workspaceCall(http,prefix+peer.space()+"/graphs/"+peerGraph.graph(),original.userToken(),null).statusCode());
    assertEquals(403,workspaceCall(http,prefix+original.space()+"/graphs/"+originalGraph,peer.userToken(),null).statusCode());
    return peerGraph;
  }

  private SavedGraph createFixedGraph(HttpClient http,String origin,B1InstallationScenario business,String generation,
      boolean statistics,String title) throws Exception {
    String path=saveGraph(http,origin,business,generation,statistics,title);
    var current=json.readTree(expect(workspaceCall(http,path,business.userToken(),null),200));
    assertEquals("VALID",current.path("analysis").path("status").asText(),() -> current.path("analysis").path("diagnostics").toString());
    return new SavedGraph(path.substring(path.lastIndexOf('/')+1),current.path("analysis").path("plan").required("planFingerprint").asText());
  }

  private Map<String,Object> verifyConfigurationSaveGuard(HttpClient http,String origin,B1InstallationScenario business,
      String generation) throws Exception {
    String path=saveGraph(http,origin,business,generation,false,"配置保存基线");
    String token=business.userToken();
    var baseline=json.readTree(expect(workspaceCall(http,path,token,null),200));
    assertEquals("VALID",baseline.path("analysis").path("status").asText());
    String graphJson=baseline.required("graphJson").asText();
    String badConfig=graphJson.replace("\\\"operator\\\"","\\\"clean\\\"");
    assertNotEquals(graphJson,badConfig,"本轮确实提交了 Schema 拒绝的算子配置");
    String rejectedRequest=attempt().value();
    var input=Map.of("saveId",rejectedRequest,"expectedRevision","1","title","非法配置不能覆盖基线",
        "graphJson",badConfig,"editorStateJson","{}");
    var preview=json.readTree(expect(workspaceCall(http,path+"/plan-preview",token,input),200)).path("analysis");
    assertEquals("INVALID",preview.path("status").asText());
    assertTrue(preview.path("diagnostics").toString().contains("PLANNING_CONFIG_SCHEMA_REJECTED"));
    var result=json.readTree(expect(workspaceCall(http,path+"/saves",token,input),422));
    assertEquals("GRAPH_CONFIGURATION_NOT_ADMITTED",result.path("code").asText());
    assertEquals(baseline,json.readTree(expect(workspaceCall(http,path,token,null),200)));
    String endpoint=origin+"/api/workbench/spaces/"+business.space();
    assertEquals(404,workspaceCall(http,endpoint+"/graph-save-requests/"+rejectedRequest,token,null).statusCode());

    // 环阻挡输入契约解析，但仍要验证环内节点配置。已核定配置的无效边可以继续保存和修复。
    var cyclic=json.readTree(graphJson);
    ((tools.jackson.databind.node.ArrayNode)cyclic.path("edges")).add(json.valueToTree(
        Map.of("edgeId","cycle-edge","from",Map.of("nodeId","clean-b","portId","out"),
            "to",Map.of("nodeId","clean-a","portId","in"))));
    var cyclicDraft=new HashMap<>(input);
    cyclicDraft.put("saveId",attempt().value());
    cyclicDraft.put("graphJson",cyclic.toString().replace("\\\"operator\\\"","\\\"clean\\\""));
    assertEquals(422,workspaceCall(http,path+"/saves",token,cyclicDraft).statusCode());
    assertEquals(baseline,json.readTree(expect(workspaceCall(http,path,token,null),200)));
    cyclicDraft.put("saveId",attempt().value());
    cyclicDraft.put("title","配置通过但连线仍需修复");
    cyclicDraft.put("graphJson",cyclic.toString());
    var saved=json.readTree(expect(workspaceCall(http,path+"/saves",token,cyclicDraft),200));
    assertEquals("COMMITTED",saved.path("phase").asText());
    assertEquals("2",saved.path("resultRevision").asText());
    var repairedLater=json.readTree(expect(workspaceCall(http,path,token,null),200));
    assertEquals("INVALID",repairedLater.path("analysis").path("status").asText());
    assertTrue(repairedLater.path("analysis").path("plan").isNull());
    assertTrue(json.readTree(repairedLater.path("graphJson").asText()).path("edges").toString().contains("cycle-edge"));
    assertEquals(0,readCount(business.space(),true));
    return Map.of("graphId",baseline.required("graphId").asText(),"unchangedRevision","1",
        "rejectedSaveId",rejectedRequest,"persistedIntentAbsent",true,"previewDiagnostics",preview.path("diagnostics"),
        "invalidCycleWithAdmittedConfigurationsRevision","2");
  }

  private String saveGraph(HttpClient http,String origin,B1InstallationScenario business,String generation,
      boolean statistics,String title) throws Exception {
    String endpoint=origin+"/api/workbench/spaces/"+business.space()+"/graphs";
    var created=json.readTree(expect(workspaceCall(http,endpoint,business.userToken(),
        Map.of("requestId",attempt().value(),"title",title)),201));
    String graph=created.required("graphId").asText();
    var nodes=new ArrayList<Map<String,String>>();
    var edges=new ArrayList<Map<String,Object>>();
    String previous=null;
    for (String node : statistics ? List.of("source","stat","sink") : List.of("source","clean-a","clean-b","sink")) {
      nodes.add(graphNode(node,Set.of("source","sink").contains(node) ? node : "operator",business.digest(),generation));
      if (previous!=null) edges.add(Map.of("edgeId","link-"+node,"from",Map.of("nodeId",previous,"portId","out"),
          "to",Map.of("nodeId",node,"portId","in")));
      previous=node;
    }
    String path=endpoint+"/"+graph;
    var saved=json.readTree(expect(workspaceCall(http,path+"/saves",business.userToken(),
        Map.of("saveId",attempt().value(),"expectedRevision","0","title",title,
            "graphJson",json.writeValueAsString(Map.of("nodes",nodes,"edges",edges)),"editorStateJson","{}")),200));
    assertEquals("COMMITTED",saved.path("phase").asText());
    assertEquals("1",saved.path("resultRevision").asText());
    return path;
  }

  private Map<String,Object> verifyTemperatureContract(HttpClient http,String origin,B1InstallationScenario business,
      String generation) throws Exception {
    String title="温度输入契约";
    String path=saveGraph(http,origin,business,generation,false,title);
    String token=business.userToken();
    var baseline=json.readTree(expect(workspaceCall(http,path,token,null),200));
    assertEquals("VALID",baseline.path("analysis").path("status").asText());
    String fingerprint=baseline.path("analysis").path("plan").required("planFingerprint").asText();
    String graph=baseline.required("graphId").asText();
    String originalGraph=baseline.required("graphJson").asText();
    var variants=List.of(Map.entry("wrong-unit","INPUT_FIELD_UNIT_MISMATCH"),Map.entry("wrong-type","INPUT_FIELD_TYPE_MISMATCH"));
    var rejected=new LinkedHashMap<String,Object>();
    int revision=1;
    for (var variant : variants) {
      var graphDocument=json.readTree(originalGraph);
      for (var node : graphDocument.required("nodes")) {
        if (node.required("nodeId").asText().equals("sink"))
          ((tools.jackson.databind.node.ObjectNode)node).put("configJson",json.writeValueAsString(
              Map.of("role","sink","inputVariant",variant.getKey())));
      }
      var current=saveTemperatureVariant(http,path,token,title,revision++,graphDocument.toString());
      var analysis=current.required("analysis");
      assertEquals("INVALID",analysis.required("status").asText());
      assertTrue(analysis.path("plan").isNull());
      var diagnostics=new ArrayList<tools.jackson.databind.JsonNode>();
      analysis.required("diagnostics").forEach(issue -> {
        if (variant.getValue().equals(issue.required("code").asText())) diagnostics.add(issue);
      });
      assertEquals(1,diagnostics.size(),analysis.toString());
      var issue=diagnostics.get(0);
      assertEquals("sink",issue.required("nodeId").asText());
      assertEquals("link-sink",issue.required("edgeId").asText());
      assertEquals("in",issue.required("portId").asText());
      assertEquals("temperature",issue.required("fieldPath").asText());
      assertTrue(json.readTree(current.required("graphJson").asText()).required("edges").toString().contains("link-sink"));
      var storedPlan=readStoredAnalysis(graph,Integer.toString(revision)).path("execution");
      assertTrue(storedPlan.isMissingNode() || storedPlan.isNull());
      rejected.put(variant.getKey(),Map.of("revision",revision,"diagnostic",issue));
    }
    var restored=saveTemperatureVariant(http,path,token,title,revision,originalGraph).required("analysis");
    assertEquals("VALID",restored.required("status").asText());
    assertEquals(fingerprint,restored.path("plan").required("planFingerprint").asText());
    assertEquals(0,readCount(business.space(),true));
    return Map.of("graphId",graph,"initialRevision",1,"repairedRevision",revision+1,
        "originalAndRepairedPlanFingerprint",fingerprint,"mismatches",rejected,"remainingPlanningReads",0);
  }

  private tools.jackson.databind.JsonNode saveTemperatureVariant(HttpClient http,String path,String token,String title,
      int previousRevision,String graphJson) throws Exception {
    var response=json.readTree(expect(workspaceCall(http,path+"/saves",token,
        Map.of("saveId",attempt().value(),"expectedRevision",Integer.toString(previousRevision),"title",title,
            "graphJson",graphJson,"editorStateJson","{}")),200));
    assertEquals("COMMITTED",response.required("phase").asText());
    assertEquals(Integer.toString(previousRevision+1),response.required("resultRevision").asText());
    return json.readTree(expect(workspaceCall(http,path,token,null),200));
  }

  private Map<String,Object> installAndBindReplacement(HttpClient http,String origin,B1InstallationScenario original,
      long generation,B1InstallationScenario replacement) throws Exception {
    var facts=new LinkedHashMap<String,Object>();
    replacement.install(http,origin,facts);
    replacement.verifyPersistentFacts(facts);
    var catalog=origin+"/api/t05/spaces/"+original.space()+"/catalog/";
    var newEntry=json.readTree(expect(workspaceCall(http,catalog+replacement.digest(),original.userToken(),null),200));
    var oldEntry=json.readTree(expect(workspaceCall(http,catalog+original.digest(),original.userToken(),null),200));
    assertEquals(original.digest(),oldEntry.path("packageDigest").asText());
    assertEquals(replacement.digest(),newEntry.path("packageDigest").asText());
    assertEquals(Long.toString(generation),oldEntry.path("catalogGeneration").asText());
    String newGeneration=newEntry.required("catalogGeneration").asText();
    String endpoint=origin+"/api/workbench/spaces/"+original.space();
    var created=json.readTree(expect(workspaceCall(http,endpoint+"/graphs",original.userToken(),
        Map.of("requestId",attempt().value(),"title","新摘要节点")),201));
    String graph=created.required("graphId").asText();
    // 保持原 Planner 夹具的边身份和上游契约，只替换一个节点的精确包绑定。
    var nodes=List.of(graphNode("source","source",original.digest(),Long.toString(generation)),
        graphNode("clean-a","operator",replacement.digest(),newGeneration),
        graphNode("clean-b","operator",original.digest(),Long.toString(generation)),
        graphNode("sink","sink",original.digest(),Long.toString(generation)));
    var edges=List.of(Map.of("edgeId","link-clean-a", "from",Map.of("nodeId","source","portId","out"),
        "to",Map.of("nodeId","clean-a","portId","in")),
        Map.of("edgeId","link-clean-b","from",Map.of("nodeId","clean-a","portId","out"),
            "to",Map.of("nodeId","clean-b","portId","in")),
        Map.of("edgeId","link-sink","from",Map.of("nodeId","clean-b","portId","out"),
            "to",Map.of("nodeId","sink","portId","in")));
    var saved=json.readTree(expect(workspaceCall(http,endpoint+"/graphs/"+graph+"/saves",original.userToken(),
        Map.of("saveId",attempt().value(),"expectedRevision","0","title","新摘要节点",
            "graphJson",json.writeValueAsString(Map.of("nodes",nodes,"edges",edges)),"editorStateJson","{}")),200));
    assertEquals("COMMITTED",saved.path("phase").asText());
    assertEquals("1",saved.path("resultRevision").asText());
    var current=json.readTree(expect(workspaceCall(http,endpoint+"/graphs/"+graph,original.userToken(),null),200));
    assertEquals("VALID",current.path("analysis").path("status").asText(),
        () -> current.path("analysis").path("diagnostics").toString());
    String fingerprint=current.path("analysis").path("plan").path("planFingerprint").asText();
    var plan=readFixedGraph(graph);
    assertEquals(fingerprint,plan.planFingerprint().value());
    var node=plan.nodes().stream().filter(item->item.resolved().nodeId().value().equals("clean-a")).findFirst().orElseThrow();
    assertEquals(replacement.digest(),node.resolved().packageDigest().value());
    assertEquals("example.test.counter",node.resolved().operatorType());
    assertEquals(newGeneration,node.catalogGeneration().value());
    facts.put("newGraph",graph);
    facts.put("newPlanFingerprint",fingerprint);
    facts.put("newGeneration",newGeneration);
    facts.put("oldDigest",original.digest());
    return facts;
  }

  private io.gewu.platform.plan.ExecutionPlan readFixedGraph(String graph) throws Exception {
    var execution=readStoredAnalysis(graph).path("execution");
    return ExecutionPlanCodec.read(new ExecutionPlanCodec.Frozen(
        new PackageDigest(execution.required("payloadDigest").asText()),execution.required("payload").asText()));
  }

  private tools.jackson.databind.JsonNode readStoredAnalysis(String graph) throws Exception {
    return readStoredAnalysis(graph,"1");
  }

  tools.jackson.databind.JsonNode readStoredAnalysis(String graph,String revision) throws Exception {
    try(var c=evidenceConnection(); var query=c.prepareStatement(
        "SELECT analysis_json FROM rule_graph_snapshot WHERE graph_id=? AND revision=?")) {
      query.setString(1,graph);
      query.setString(2,revision);
      try(var rows=query.executeQuery()) {
        assertTrue(rows.next());
        return json.readTree(rows.getString(1));
      }
    }
  }

  private static Map<String,String> graphNode(String id,String role,String digest,String generation) {
    return Map.of("nodeId",id,"packageDigest",digest,"operatorType","example.test.counter",
        "catalogGeneration",generation,"configJson","{\"role\":\""+role+"\"}");
  }

  record Browser(int managementPort,int pluginPort,String managementOrigin,String pluginOrigin,
      byte[] packaged,Path nginxPrefix,String nginxBinary) {}

  private Browser browserOrigins(Path root,byte[] original) throws Exception {
    int management = port(), plugin;
    do { plugin = port(); } while (plugin == management);
    var origin = "http://localhost:" + management;
    var page = Files.readString(SourcePolicy.root().resolve("workbench-ui/tests/acceptance/graph-role-page.html"))
        .replace("__MANAGEMENT_ORIGIN__",json.writeValueAsString(origin));
    return new Browser(management,plugin,origin,"http://127.0.0.1:" + plugin,
        CatalogLifecycleNginxIT.previewFixture(original,page,null),Files.createDirectory(root.resolve("nginx")),
        Objects.requireNonNull(System.getProperty("t09.nginx")));
  }

  static void configurePreview(Path root,Browser browser,B1InstallationScenario business,
      Properties pkg,Properties workbench) throws Exception {
    byte[] key = new byte[32];
    new java.security.SecureRandom().nextBytes(key);
    var keyFile = Files.write(root.resolve("resource.key"),key);
    var resources = new Properties();
    resources.setProperty("management.origin",browser.managementOrigin());
    resources.setProperty("plugin.origin",browser.pluginOrigin());
    resources.setProperty("resource.key-file",keyFile.toString());
    resources.setProperty("resource.temp-directory",Files.createDirectory(root.resolve("resources")).toString());
    pkg.setProperty("gewu.t06.enabled","true");
    pkg.setProperty("gewu.t06.runtime-file",save(root.resolve("preview.properties"),resources).toString());
    var sessions = new Properties();
    sessions.setProperty("management.origin",browser.managementOrigin());
    sessions.setProperty("plugin.origin",browser.pluginOrigin());
    sessions.setProperty("connections.file",Objects.requireNonNull(System.getProperty("t02.connections")));
    sessions.setProperty("service.actor",business.serviceActor());
    sessions.setProperty("reconcile.delay-millis","200");
    workbench.setProperty("gewu.t06.workbench-enabled","true");
    workbench.setProperty("gewu.t06.workbench-file",save(root.resolve("sessions.properties"),sessions).toString());
  }

  private interface Revoke { void run() throws Exception; }
  private record AccessChange(String reader, Revoke revoke) {}

  private Object runScopeBrowser(Path root,Path evidence,HttpClient http,Browser browser,B1InstallationScenario business,
      B1InstallationScenario peer,String reader,String packageOrigin,String workbenchOrigin,String graph,String peerGraph,
      AccessChange change)
      throws Exception {
    Process nginx=null,chrome=null;
    try {
      nginx=new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(),browser.nginxPrefix(),browser.managementPort(),
          browser.pluginPort(),URI.create(workbenchOrigin).getPort(),URI.create(packageOrigin).getPort(),browser.pluginOrigin());
      awaitHttp(http,browser.managementOrigin(),nginx);
      var config=new LinkedHashMap<String,Object>(Map.of("managementOrigin",browser.managementOrigin(),"pluginOrigin",browser.pluginOrigin(),
          "left",Map.of("space",business.space(),"graph",graph,"token",business.userToken(),"readerToken",reader),
          "right",Map.of("space",peer.space(),"graph",peerGraph,"token",peer.userToken()),
          "evidenceFile",evidence.resolve("browser-scope-facts.json").toString(),
          "privateFailureFile",root.resolve("browser-scope-private-error.txt").toString()));
      if (change!=null) config.put("sharedReader",change.reader());
      var privateConfig=Files.writeString(root.resolve("browser-scope-private.json"),json.writeValueAsString(config));
      chrome=new ProcessBuilder(Objects.requireNonNull(System.getProperty("t07.node")),
          "tests/acceptance/scope-nginx-runner.mjs",privateConfig.toString())
          .directory(SourcePolicy.root().resolve("workbench-ui").toFile()).redirectErrorStream(true)
          .redirectOutput(evidence.resolve("browser-scope-runner.log").toFile()).start();
      if (change!=null) {
        var request=root.resolve("revoke-peer");
        long until=System.nanoTime()+Duration.ofSeconds(100).toNanos();
        while (!Files.exists(request) && chrome.isAlive() && System.nanoTime()<until) Thread.sleep(100);
        assertTrue(Files.exists(request),"browser did not reach revocation");
        change.revoke().run();
        Files.createFile(root.resolve("revoked"));
      }
      assertTrue(chrome.waitFor(140,TimeUnit.SECONDS),"owned Chrome scope test timed out");
      assertEquals(0,chrome.exitValue(),"inspect browser scope facts and private failure if present");
      var report=json.readTree(Files.readString(evidence.resolve("browser-scope-facts.json")));
      assertTrue(report.path("complete").asBoolean());
      assertEquals(2,report.path("sessions").size());
      if (change!=null) {
        assertTrue(report.path("workspace").path("complete").asBoolean());
        assertEquals(403,report.path("workspace").path("revoked").asInt());
      }
      var released=new ArrayList<Map<String,Object>>();
      for (var session : report.path("sessions")) {
        var proof=new LinkedHashMap<String,Object>();
        verifyPreviewFacts(session.path("sessionId").asText(),session.path("space").asText(),proof);
        released.add(proof);
      }
      return Map.of("browser",report,"closedSessions",released);
    } finally {
      if (chrome!=null) stop(chrome);
      CatalogLifecycleNginxIT.stopNginx(nginx,browser.nginxBinary(),browser.nginxPrefix(),root);
    }
  }

  private Object runBrowser(Path root,Path evidence,HttpClient http,Browser browser,B1InstallationScenario business,
      String packageOrigin,String workbenchOrigin,Map<String,Object> workbenchProof) throws Exception {
    Process nginx = null, chrome = null;
    try {
      nginx = new CatalogLifecycleNginxIT().startNginx(browser.nginxBinary(),browser.nginxPrefix(),
          browser.managementPort(),browser.pluginPort(),URI.create(workbenchOrigin).getPort(),
          URI.create(packageOrigin).getPort(),browser.pluginOrigin());
      awaitHttp(http,browser.managementOrigin(),nginx);
      var config = Map.of("managementOrigin",browser.managementOrigin(),"pluginOrigin",browser.pluginOrigin(),
          "spaceId",business.space(),"userToken",business.userToken(),"graphId",workbenchProof.get("graphId"),
          "evidenceFile",evidence.resolve("browser-facts.json").toString(),"screenshotFile",evidence.resolve("graph-workbench.png").toString(),
          "privateFailureFile",root.resolve("browser-private-error.txt").toString());
      var privateConfig = Files.writeString(root.resolve("browser-private.json"),json.writeValueAsString(config));
      chrome = new ProcessBuilder(Objects.requireNonNull(System.getProperty("t07.node")),
          "tests/acceptance/graph-nginx-runner.mjs",privateConfig.toString())
          .directory(SourcePolicy.root().resolve("workbench-ui").toFile()).redirectErrorStream(true)
          .redirectOutput(evidence.resolve("browser-runner.log").toFile()).start();
      assertTrue(chrome.waitFor(185,TimeUnit.SECONDS),"owned Chrome graph test timed out");
      assertEquals(0,chrome.exitValue(),"inspect graph browser facts and the private test failure if present");
      var result = json.readTree(Files.readString(evidence.resolve("browser-facts.json")));
      assertTrue(result.path("complete").asBoolean());
      assertEquals("5",result.path("savedRevision").asText());
      assertEquals(1,result.path("saveCalls").asInt());
      var lateSave = result.path("lateSave");
      assertEquals("3",lateSave.path("baseRevision").asText());
      assertEquals("4",lateSave.path("resultRevision").asText());
      assertFalse(lateSave.path("saveId").asText().isBlank());
      assertNotEquals(lateSave.path("submittedTitle").asText(),lateSave.path("localTitle").asText());
      var releases = new ArrayList<Map<String,Object>>();
      try (var evidenceRead=evidenceConnection()) {
        evidenceRead.setReadOnly(true);
        for (var session : result.path("sessions")) {
          var release=new LinkedHashMap<String,Object>();
          release.put("sessionId",session.asText());
          verifyPreviewFacts(evidenceRead,session.asText(),business.space(),release);
          releases.add(release);
        }
        assertEquals(0,readCount(evidenceRead,business.space(),true));
      }
      assertEquals(4,releases.size());
      String graphId = workbenchProof.get("graphId").toString();
      var response = workspaceCall(http,workbenchOrigin + "/api/workbench/spaces/" + business.space() + "/graphs/" + graphId,
          business.userToken(),null);
      var saved = json.readTree(expect(response,200));
      assertEquals("5",saved.path("revision").asText());
      assertEquals("VALID",saved.path("analysis").path("status").asText());
      assertEquals(3,saved.path("analysis").path("plan").path("stages").size());
      var hashes = new LinkedHashMap<String,String>();
      for (String module : List.of("package-service","workbench-service"))
        hashes.put(module,CatalogLifecycleNginxIT.hashFile(serviceArtifact(module)));
      Path verifier = System.getProperty("verification.service-artifacts") == null
          ? SourcePolicy.root().resolve("plugin-verifier/target/plugin-verifier-0.1.0-SNAPSHOT.jar")
          : B1InstallationScenario.fixedRuntimeMaterial(root,"plugin-verifier");
      hashes.put("plugin-verifier",CatalogLifecycleNginxIT.hashFile(verifier));
      try (var files = Files.walk(browser.nginxPrefix().resolve("ui"))) {
        Path ui = browser.nginxPrefix().resolve("ui");
        for (var file : files.filter(Files::isRegularFile).toList())
          if (!file.getFileName().toString().equals("workbench-runtime.json"))
            hashes.put(ui.relativize(file).toString(),CatalogLifecycleNginxIT.hashFile(file));
      }
      return Map.of("browser",result,"closedSessions",releases,"persistedRevision","5",
          "planFingerprint",saved.path("analysis").path("plan").path("planFingerprint").asText(),"executedArtifactSha256",hashes);
    } finally {
      if (chrome != null) stop(chrome);
      CatalogLifecycleNginxIT.stopNginx(nginx,browser.nginxBinary(),browser.nginxPrefix(),root);
    }
  }

  static String awaitOrigin(String module, Process owner, Path evidence) throws Exception {
    Path log;
    try (var files = Files.list(evidence)) {
      // 同目录的制品摘要也使用服务名前缀。端口只能从实际进程日志读取。
      log = files.filter(file -> {
        String name = file.getFileName().toString();
        return name.startsWith(module + "-") && name.endsWith(".log");
      }).findFirst().orElseThrow();
    }
    var port = java.util.regex.Pattern.compile("Tomcat started on port (\\d+)");
    long deadline = System.nanoTime() + Duration.ofSeconds(Long.getLong("gewu.fixture-service-startup-seconds", 40L)).toNanos();
    do {
      assertTrue(owner.isAlive(),"owned application exited before choosing a port");
      try (var lines = Files.lines(log)) {
        var found = lines.map(port::matcher).filter(java.util.regex.Matcher::find).findFirst();
        if (found.isPresent()) return "http://127.0.0.1:" + found.get().group(1);
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("owned application port not observed for " + module + ", pid=" + owner.pid());
  }

  static Path planningRuntime(Path root) throws Exception {
    var runtime = new Properties();
    try (var in = Files.newBufferedReader(root.resolve("runtime.properties"))) { runtime.load(in); }
    Path lib = SourcePolicy.root().resolve("plugin-verifier/target/planning-runtime/lib");
    for (String artifact : List.of("contract-json","jackson-annotations","jackson-core","jackson-databind")) {
      if (System.getProperty("verification.service-artifacts") != null) {
        runtime.setProperty("runtime." + artifact,B1InstallationScenario.fixedRuntimeMaterial(root,artifact).toString());
        continue;
      }
      try (var files = Files.list(lib)) {
        var matches = files.filter(p -> p.getFileName().toString().startsWith(artifact + "-")).toList();
        assertEquals(1,matches.size());
        runtime.setProperty("runtime." + artifact,matches.get(0).toString());
      }
    }
    return save(root.resolve("planning-runtime.properties"),runtime);
  }

  static void applyPlanningMigration() throws Exception {
    try (var connection = evidenceConnection()) {
      var runner = new org.apache.ibatis.jdbc.ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      for (String path : List.of(
          "package-service/src/main/resources/db/migration/V015__package_graph_references.sql",
          "package-service/src/main/resources/db/migration/V016__graph_reference_operator_type_length.sql", "package-service/src/main/resources/db/migration/V021__operator_version_decisions.sql",
          "package-service/src/main/resources/db/migration/V017__package_planning_read.sql",
          "workbench-service/src/main/resources/db/migration/V002__rule_graph_drafts.sql",
          "workbench-service/src/main/resources/db/migration/V003__rule_graph_save_intents.sql")) {
        try (var sql = Files.newBufferedReader(SourcePolicy.root().resolve(path))) { runner.runScript(sql); }
      }
    }
  }

  private List<Map<String,Object>> profileBindings(String space,String digest) {
    return List.of(
        Map.of("spaceId",space,"packageDigest",digest,"configJson","{\"role\":\"source\"}","role","SOURCE",
            "connectorProfile","sample-in","connectorDescriptorDigest",digest,"retainedPartitionOutputs",List.of("out")),
        Map.of("spaceId",space,"packageDigest",digest,"configJson","{\"role\":\"operator\"}","role","OPERATOR",
            "fusionSafe",true,"retainedPartitionOutputs",List.of("out")),
        Map.of("spaceId",space,"packageDigest",digest,"configJson","{\"role\":\"sink\"}","role","SINK",
            "connectorProfile",ControlStartScenario.sampleSinkProfile(),"connectorDescriptorDigest",digest));
  }

  private String profile(String space,String digest,String replacementDigest,B1InstallationScenario peer) {
    var bindings=new ArrayList<>(profileBindings(space,digest));
    if (peer!=null) bindings.addAll(profileBindings(peer.space(),peer.digest()));
    // 新包仍需按空间和摘要预批准其确切执行画像。上传和目录可用不会授予执行能力。
    if (replacementDigest!=null) bindings.add(Map.of("spaceId",space,"packageDigest",replacementDigest,
        "configJson","{\"role\":\"operator\"}","role","OPERATOR","fusionSafe",true,
        "retainedPartitionOutputs",List.of("out")));
    var profile=new LinkedHashMap<String,Object>(Map.of("profile","fixture-v1","ordering",List.of("ordered"),
        "time",List.of("event-time"),"publication",List.of("append"),"resourceClasses",List.of("default"),
        "exchange",Map.of("FORWARD",List.of("ordered")),"bindings",bindings));
    if (Boolean.getBoolean("wp05.state")) {
      // 由验收部署显式声明运行端实际支持的编码、分区和交换能力。
      profile.put("ordering",List.of("ordered","unordered"));
      profile.put("exchange",Map.of("KEY_BY",List.of("ordered"),"REBALANCE",List.of("unordered")));
      profile.put("keyEncodings",List.of("device-key"));
      profile.put("stateFormats",List.of(Map.of("kind","VALUE","codecId","public-value-json","version","1")));
    }
    return json.writeValueAsString(profile);
  }

  private Map<String,Object> workspace(HttpClient http,String base,B1InstallationScenario business,String reader,long generation,
      Path graphFile,Path proxyFile,ControlStartScenario control)
      throws Exception {
    String endpoint = base + "/api/workbench/spaces/" + business.space();
    var create = Map.of("requestId",attempt().value(),"title","温度清洗");
    assertEquals(403,workspaceCall(http,endpoint + "/graphs",reader,create).statusCode());
    var created = json.readTree(expect(workspaceCall(http,endpoint + "/graphs",business.userToken(),create),201));
    String graph = created.required("graphId").asText();
    String graphPath = endpoint + "/graphs/" + graph;
    assertEquals("0",created.required("resultRevision").asText());
    assertEquals(graph,json.readTree(expect(workspaceCall(http,endpoint + "/graphs",business.userToken(),create),201))
        .required("graphId").asText());

    var nodes = new ArrayList<Map<String,String>>();
    var edges = new ArrayList<Map<String,Object>>();
    String previous = null;
    boolean statistics=Boolean.getBoolean("wp05.state");
    var graphNodes=statistics ? List.of("source","stat","sink") : List.of("source","clean-a","clean-b","sink");
    for (String id : graphNodes) {
      String role = Set.of("source","sink").contains(id) ? id : "operator";
      nodes.add(graphNode(id,role,business.digest(),Long.toString(generation)));
      if (previous != null) edges.add(Map.of("edgeId","link-" + id,"from",Map.of("nodeId",previous,"portId","out"),
          "to",Map.of("nodeId",id,"portId","in")));
      previous = id;
    }
    String graphJson = json.writeValueAsString(Map.of("nodes",nodes,"edges",edges));
    var input = Map.of("saveId",attempt().value(),"expectedRevision","0","title","温度清洗",
        "graphJson",graphJson,"editorStateJson","{\"zoom\":1}");
    var preview = json.readTree(expect(workspaceCall(http,graphPath + "/plan-preview",business.userToken(),input),200));
    assertEquals("VALID",preview.path("analysis").path("status").asText(),
        () -> preview.path("analysis").path("diagnostics").toString());
    assertEquals(3,preview.path("analysis").path("plan").path("stages").size());
    assertEquals(2,preview.path("analysis").path("plan").path("exchanges").size());
    assertEquals(statistics ? "stat" : "clean-a",preview.path("analysis").path("plan").path("stages").get(1)
        .path("nodeIds").get(0).asText());
    if (statistics) {
      var modes=new HashSet<String>();
      preview.path("analysis").path("plan").path("exchanges").forEach(exchange -> modes.add(exchange.path("mode").asText()));
      assertEquals(Set.of("KEY_BY","REBALANCE"),modes);
    }
    assertEquals("0",preview.path("revision").asText());
    assertEquals("0",json.readTree(expect(workspaceCall(http,graphPath,reader,null),200)).required("revision").asText());

    var saved = json.readTree(expect(workspaceCall(http,graphPath + "/saves",business.userToken(),input),200));
    assertEquals("COMMITTED",saved.required("phase").asText());
    assertEquals("1",saved.required("resultRevision").asText());
    int reads = readCount(business.space(),false);
    var repeated = expect(workspaceCall(http,graphPath + "/saves",business.userToken(),input),200);
    assertEquals(saved,json.readTree(repeated));
    assertEquals(reads,readCount(business.space(),false),"accepted save replay may not run the Planner again");
    var changed = new HashMap<>(input);
    changed.put("editorStateJson","{\"zoom\":2}");
    assertEquals(409,workspaceCall(http,graphPath + "/saves",business.userToken(),changed).statusCode());
    assertEquals(409,workspaceCall(http,graphPath + "/plan-preview",business.userToken(),input).statusCode());
    var durable = json.readTree(expect(workspaceCall(http,graphPath,reader,null),200));
    assertEquals("1",durable.required("revision").asText());
    assertEquals("VALID",durable.path("analysis").path("status").asText());
    String fingerprint = preview.path("analysis").path("plan").path("planFingerprint").asText();
    assertFalse(fingerprint.isEmpty());
    assertEquals(fingerprint,durable.path("analysis").path("plan").path("planFingerprint").asText());
    assertFalse(durable.path("analysis").has("execution"));
    try (var c = evidenceConnection(); var q = c.prepareStatement(
        "SELECT analysis_json FROM rule_graph_snapshot WHERE graph_id=? AND revision='1'")) {
      q.setString(1,graph);
      try (var rows = q.executeQuery()) {
        assertTrue(rows.next());
        var execution = json.readTree(rows.getString(1)).path("execution");
        assertTrue(execution.path("payload").isString(),"valid saved graph requires a durable full execution plan");
        assertEquals(fingerprint,json.readTree(execution.path("payload").asText()).path("planFingerprint").asText());
      }
    }
    int beforePreparation=readCount(business.space(),false);
    var prepared=storedProbe(graphFile,proxyFile,business,graph,fingerprint,false);
    assertEquals(beforePreparation,readCount(business.space(),false),"prepare must use saved typed plan without invoking plugins");
    if (control!=null) control.beforeGraphChange(graph,fingerprint);
    var queried = json.readTree(expect(workspaceCall(http,endpoint + "/graph-save-requests/" + input.get("saveId"),
        business.userToken(),null),200));
    assertEquals(saved,queried);
    assertEquals(created,json.readTree(expect(workspaceCall(http,endpoint + "/graph-create-requests/" + create.get("requestId"),
        business.userToken(),null),200)));
    assertTrue(Set.of(403,404).contains(workspaceCall(http,
        base + "/api/workbench/spaces/foreign-" + business.space() + "/graphs/" + graph,business.userToken(),null).statusCode()));
    var injected = new HashMap<>(input);
    injected.put("analysisState","VALID");
    assertEquals(400,workspaceCall(http,graphPath + "/saves",business.userToken(),injected).statusCode());
    injected.remove("analysisState");
    injected.put("graphJson","{\"nodes\":[],\"nodes\":[],\"edges\":[]}");
    assertEquals(400,workspaceCall(http,graphPath + "/saves",business.userToken(),injected).statusCode());
    var stale = Map.of("saveId",attempt().value(),"expectedRevision","0","title","过期草稿",
        "graphJson","{\"nodes\":[],\"edges\":[]}","editorStateJson","{}");
    var conflict = json.readTree(expect(workspaceCall(http,graphPath + "/saves",business.userToken(),stale),409));
    assertEquals("CAS_CONFLICT",conflict.path("reason").asText());
    assertEquals(conflict,json.readTree(expect(workspaceCall(http,endpoint + "/graph-save-requests/" + stale.get("saveId"),
        business.userToken(),null),200)));
    var incomplete = Map.of("saveId",attempt().value(),"expectedRevision","1","title","未编辑完成",
        "graphJson","{\"nodes\":[],\"edges\":[]}","editorStateJson","{}");
    var next = json.readTree(expect(workspaceCall(http,graphPath + "/saves",business.userToken(),incomplete),200));
    assertEquals("2",next.required("resultRevision").asText());
    var partial = json.readTree(expect(workspaceCall(http,graphPath,reader,null),200));
    assertEquals("PARTIAL",partial.path("analysis").path("status").asText());
    assertTrue(partial.path("analysis").path("plan").isNull());

    // 普通图通过合法角色配置移除一个端口。浏览器可通过原配置页还原端口，同时保持边身份。
    var invalidEdgeGraph=json.readTree(graphJson);
    if (statistics) {
      ((ObjectNode)invalidEdgeGraph.path("edges").get(0).path("to")).put("portId","removed-input");
    } else {
      ((ObjectNode)invalidEdgeGraph.path("nodes").get(1)).put("configJson","{\"role\":\"source\"}");
    }
    var invalid = Map.of("saveId",attempt().value(),"expectedRevision","2","title","配置待修复",
        "graphJson",invalidEdgeGraph.toString(),"editorStateJson","{}");
    var invalidSaved = json.readTree(expect(workspaceCall(http,graphPath + "/saves",business.userToken(),invalid),200));
    assertEquals("3",invalidSaved.required("resultRevision").asText());
    var retained = json.readTree(expect(workspaceCall(http,graphPath,reader,null),200));
    assertEquals("INVALID",retained.path("analysis").path("status").asText());
    assertTrue(retained.path("analysis").path("plan").isNull());
    assertTrue(retained.path("analysis").path("diagnostics").toString().contains("EDGE_TARGET_PORT_NOT_FOUND"));
    try (var c = evidenceConnection(); var q = c.prepareStatement(
        "SELECT COUNT(*), MIN(validation_attempt_id) FROM package_graph_reference WHERE space_id=? AND graph_id=? AND state='ACTIVE'")) {
      q.setString(1,business.space());
      q.setString(2,graph);
      try (var rows = q.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(1,rows.getInt(1));
        assertEquals(preview.path("analysis").path("nodes").get(0).path("validationAttempt").asText(),rows.getString(2));
      }
    }
    var denied=storedProbe(graphFile,proxyFile,business,graph,fingerprint,true);
    String currentRevision="3";
    if (Boolean.getBoolean("wp07.resume") && control!=null) {
      var ready=Map.of("saveId",attempt().value(),"expectedRevision","3","title","用于显式新建的有效版本",
          "graphJson",graphJson,"editorStateJson","{}");
      var savedFresh=json.readTree(expect(workspaceCall(http,graphPath+"/saves",business.userToken(),ready),200));
      currentRevision=savedFresh.required("resultRevision").asText();
      assertEquals("4",currentRevision);
      var current=json.readTree(expect(workspaceCall(http,graphPath,reader,null),200));
      assertEquals("VALID",current.path("analysis").path("status").asText());
      control.freshPlan(currentRevision,current.path("analysis").path("plan").path("planFingerprint").asText());
    }
    return Map.of("graphId",graph,"plannedRevision","1","currentRevision",currentRevision,"planFingerprint",fingerprint,
        "requestReplayed",true,"stalePreviewRejected",true,"sameRequestChangedContentRejected",true,
        "durableConflict",true,"historicalPackageReferenceActive",true,"preparation",Map.of("accepted",prepared,"rejected",denied));
  }

  private HttpResponse<String> workspaceCall(HttpClient http,String target,String token,Map<String,?> body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofSeconds(50)).header("Authorization","Bearer " + token);
    if (body != null) request.header("Content-Type","application/json")
        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    else request.GET();
    return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
  }

  private static String expect(HttpResponse<String> response,int status) {
    assertEquals(status,response.statusCode(),() -> "graph workbench HTTP status " + response.statusCode());
    return response.body();
  }

  private static int readCount(String space,boolean outstandingOnly) throws Exception {
    try (var c=evidenceConnection()) {
      return readCount(c,space,outstandingOnly);
    }
  }

  private static int readCount(Connection c,String space,boolean outstandingOnly) throws Exception {
    try (var query=c.prepareStatement("SELECT COUNT(*) FROM package_planning_read WHERE space_id=? AND (?=FALSE OR released=FALSE)")) {
      query.setString(1,space);
      query.setBoolean(2,outstandingOnly);
      try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getInt(1); }
    }
  }

  private static Node node(B1InstallationScenario business,long generation,String unit) {
    var dictionary = new Identity("units");
    var resource = new ResourceSnapshot(dictionary,ResourceSnapshot.Kind.UNIT_DICTIONARY,
        PackageDigest.ofBytes(new byte[]{1}),
        new PublicValue.ObjectValue(Map.of("temperature",new PublicValue.TextValue(unit))),Set.of("read","describe"));
    return new Node(new Identity(business.space()),new Identity("source"),new PackageDigest(business.digest()),
        "example.test.counter",new Revision(Long.toString(generation)),"{\"role\":\"source\"}",
        new Context(new Revision("1"),Map.of(dictionary,resource)));
  }

  private static HttpResponse<String> post(HttpClient client,URI target,String user,String service,Request request)
      throws Exception {
    var builder = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(25))
        .header("Content-Type","application/json").header("Authorization","Bearer " + user);
    if (service != null) builder.header("X-Gewu-Service-Authorization","Bearer " + service);
    return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(PackagePlanningWire.write(request))).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static Response reply(HttpResponse<String> observed,Request request) {
    assertEquals(200,observed.statusCode(),observed.body());
    var reply = PackagePlanningWire.response(observed.body());
    assertEquals(PlanningWire.digest(PackagePlanningWire.write(request)),reply.requestDigest());
    return reply;
  }

  private static Map<?,?> probe(Path graph,Path proxy,B1InstallationScenario business,long generation) throws Exception {
    return invokeProbe("run",new Class<?>[]{String.class,String.class,String.class,String.class,String.class,String.class,long.class},
        graph.toString(),proxy.toString(),"Bearer " + business.userToken(),business.space(),business.digest(),"example.test.counter",generation);
  }

  private static Map<?,?> storedProbe(Path graph,Path proxy,B1InstallationScenario business,String graphId,
      String fingerprint,boolean stale) throws Exception {
    var signature=new Class<?>[]{String.class,String.class,String.class,String.class,String.class,String.class,String.class,
        String.class,boolean.class};
    var inputs=new Object[]{graph.toString(),proxy.toString(),"Bearer " + business.userToken(),business.space(),
        business.digest(),graphId,fingerprint,ControlStartScenario.sampleSinkProfile(),stale};
    try {
      return invokeProbe("checkFrozen",signature,inputs);
    } catch (RuntimeException failure) {
      boolean connectionUnavailable=false;
      for (Throwable cause=failure; cause!=null; cause=cause.getCause()) {
        if (cause instanceof java.sql.SQLTransientConnectionException) {
          connectionUnavailable=true;
          break;
        }
      }
      if (!connectionUnavailable) throw failure;
      // 该探针只读取同一图修订和固定计划，可在池连接超时后重读一次。
      System.out.println("Stored graph read could not obtain a connection; retrying the same immutable inputs once");
      try {
        return invokeProbe("checkFrozen",signature,inputs);
      } catch (Exception retryFailed) {
        retryFailed.addSuppressed(failure);
        throw retryFailed;
      }
    }
  }

  private static Map<?,?> invokeProbe(String method,Class<?>[] argumentTypes,Object... arguments) throws Exception {
    var target = SourcePolicy.root().resolve("workbench-service/target");
    var classpath = new java.net.URL[]{target.resolve("classes").toUri().toURL(),target.resolve("test-classes").toUri().toURL()};
    try (var classes = new java.net.URLClassLoader(classpath,GraphPlanningApplicationsIT.class.getClassLoader())) {
      var thread = Thread.currentThread();
      var prior = thread.getContextClassLoader();
      thread.setContextClassLoader(classes);
      try {
        var check = classes.loadClass("io.gewu.platform.workbench.graph.GraphPlanningHttpProbe");
        return (Map<?,?>) check.getMethod(method,argumentTypes).invoke(null,arguments);
      } catch (java.lang.reflect.InvocationTargetException failure) {
        if (failure.getCause() instanceof Exception cause) throw cause;
        if (failure.getCause() instanceof Error cause) throw cause;
        throw failure;
      } finally { thread.setContextClassLoader(prior); }
    }
  }

  private static Identity attempt() { return new Identity(UUID.randomUUID().toString()); }
}
