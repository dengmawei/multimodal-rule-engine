package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.workbench.graph.api.IsolatedTrialController;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.domain.GraphException;
import io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只在独占的工作台联验类路径中使用。每个场景分别拥有图、材料、身份、目录和报告库。 */
public class BrowserTrial {
  public static void exercise(Path root) throws Exception {
    run(root, "timely", true, false);
    run(root, "strict", true, true);
    run(root, "alarm", false, true);
  }

  private static void run(Path root, String name, boolean window, boolean strict) throws Exception {
    var test = new TrialReplayIT();
    test.root = Files.createDirectory(root.resolve(name));
    var sample = script(window, strict, true, true);
    var fixture = new TrialFixture(test.root, window, strict, List.of(sample));
    var catalog = test.setup(fixture);
    var token = UUID.randomUUID().toString();
    var revoked = new AtomicBoolean();
    // 覆盖原演练固定身份。只接受本轮随机令牌和精确空间，每次查证重新授权。
    doAnswer(call -> {
      if (revoked.get() || !("Bearer " + token).equals(call.getArgument(0))
          || !"plant".equals(call.getArgument(1)) || !Boolean.TRUE.equals(call.getArgument(2)))
        throw new GraphException("ACCESS_DENIED",403);
      return ACTOR;
    }).when(test.permissions).authorizeDebug(anyString(), anyString(), anyBoolean());
    var service = new IsolatedTrials(test.permissions, catalog, test.store, Clock.systemUTC());
    var server = new org.apache.catalina.startup.Tomcat();
    server.setBaseDir(Files.createTempDirectory(root, "tomcat").toString());
    server.setPort(0);
    server.getConnector().setProperty("address", "127.0.0.1");
    var context = server.addContext("", Files.createTempDirectory(root, "www").toString());
    var web = new org.springframework.web.context.support.AnnotationConfigWebApplicationContext();
    web.register(Web.class);
    web.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("trialApi", new IsolatedTrialController(service)));
    org.apache.catalina.startup.Tomcat.addServlet(context, "mvc",
        new org.springframework.web.servlet.DispatcherServlet(web)).setLoadOnStartup(1);
    context.addServletMappingDecoded("/", "mvc");
    try {
      server.start();
      var plan = service.plan("Bearer " + token, "plant", GRAPH);
      var material = new TreeMap<String,Object>();
      material.put("plan",plan.plan());
      material.put("steps",sample.steps().stream().map(s -> project(s,window)).toList());
      material.put("policy",strict ? "STRICT" : "TIMELY");
      material.put("unit",window ? "℃" : "event");
      material.put("sampleVersion",sample.sampleVersion());
      material.put("clockScriptId",sample.clockScriptId());
      material.put("expectationId",sample.expectationId());
      material.put("expected",sample.expected());
      material.put("scriptDigest",PackageDigest.ofBytes(GraphDocuments.write(sample).getBytes(UTF_8)).value());
      var file = test.root.resolve("projection.json");
      Files.writeString(file,GraphDocuments.write(material));

      var ui = Path.of(System.getenv("TRIAL_UI"));
      var builder = new ProcessBuilder("node","tests/acceptance/isolated-trial/browser.mjs",
          name,Integer.toString(server.getConnector().getLocalPort()),file.toString());
      builder.directory(ui.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
      builder.environment().put("TRIAL_BEARER",token);
      var child = builder.start();
      try (var commands = child.inputReader(UTF_8); var ack = child.outputWriter(UTF_8)) {
        // 夹具通过父子进程管道切换原图头和授权，不给浏览器开放写入路由。
        for (String action; (action = commands.readLine()) != null;) {
          switch(action) {
            case "advance" -> test.revision = "2";
            case "revoke" -> revoked.set(true);
            default -> throw new IllegalArgumentException("unexpected test operation");
          }
          ack.write("ok\n");
          ack.flush();
        }
        assertEquals(0, child.waitFor(), name);
        assertTrue(revoked.get());
        assertEquals(2,test.reports.size());
        verify(test.drafts,never()).save(any(),any(),any(),any(),any());
        verify(test.permissions,atLeastOnce()).authorizeDebug(anyString(),eq("plant"),eq(true));
        verifyNoMoreInteractions(test.permissions);
      } finally {
        if(child.isAlive())child.destroy();
      }
    } finally {
      server.stop();
      server.destroy();
    }
  }

  private static Map<String,Object> project(Step step,boolean window) {
    var row = new TreeMap<String,Object>();
    row.put("at",step.atMillis());
    if(step.kind()==Kind.DATA){
      var record = new EventRecordJsonCodec().decode(step.event());
      var point = GraphDocuments.read(step.event()).at("/value/payload/data/values/"
          + (window ? "value" : "meanTemperature") + "/data/value");
      row.put("kind","sample");
      row.put("point",step.source());
      row.put("sampled",record.eventTime().instant().toEpochMilli());
      row.put("value",point.isMissingNode()?null:new java.math.BigDecimal(point.asString()));
      assertEquals(step.atMillis(),step.receivedMillis().longValue());
    }else{
      row.put("kind",step.kind().name().toLowerCase(Locale.ROOT));
      if(step.source()!=null){
        row.put("source",step.source());
        row.put("through",step.throughMillis());
      }
    }
    return row;
  }
}
