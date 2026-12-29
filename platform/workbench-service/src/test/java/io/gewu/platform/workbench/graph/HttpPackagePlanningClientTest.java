package io.gewu.platform.workbench.graph;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.*;

class HttpPackagePlanningClientTest {
  private static final Identity SPACE = new Identity("space");
  private static final Identity NODE = new Identity("node");
  private static final PackageDigest PACKAGE = PackageDigest.ofBytes(new byte[]{1});
  private static final Basis BASIS = new Basis(new Identity("catalog"), new Identity("validation"), PACKAGE);
  private static final Context CONTEXT = new Context(new Revision("9"), Map.of());
  private static final String USER_HEADER = "Bearer " + "u".repeat(32);
  private static final String SERVICE_TOKEN = "s".repeat(32);
  private final AtomicReference<String> firstResolution = new AtomicReference<>();
  private final AtomicReference<Request> observed = new AtomicReference<>();
  private final AtomicReference<String> headers = new AtomicReference<>();
  private final AtomicReference<String> recheck = new AtomicReference<>();
  private final AtomicReference<String> behavior = new AtomicReference<>("NORMAL");
  private final AtomicInteger redirected = new AtomicInteger();
  private HttpPackagePlanningClient client;
  private HttpServer server;

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/internal/package-planning/spaces/space/nodes",this::reply);
    server.createContext("/should-not-follow", exchange -> {
      redirected.incrementAndGet();
      exchange.close();
    });
    server.start();
    var settings = new Properties();
    settings.setProperty("package-service-url","http://127.0.0.1:" + server.getAddress().getPort());
    client = new HttpPackagePlanningClient(new PackageServiceLocator(settings,null),SERVICE_TOKEN,Duration.ofSeconds(3));
  }
  @AfterEach void stop() { server.stop(0); }

  @Test void bindsBothCallsAndRejectsReplayForChangedInputs() throws Exception {
    var planner = client.bind(USER_HEADER,SPACE,Map.of(NODE,CONTEXT));
    var discovery = planner.discover(node()).value();
    assertEquals(USER_HEADER + "|Bearer " + SERVICE_TOKEN,headers.get());
    assertEquals(CONTEXT,observed.get().node().context());
    assertEquals(new Revision("9007199254740993"), observed.get().node().catalogGeneration());
    assertEquals("OK",planner.resolve(discovery,new InputContracts(Map.of())).code());
    behavior.set("REPLAY");
    var edge = new InputContracts.Binding(new Identity("different-edge"),new Identity("producer"),"out",measurement());
    var changed = new InputContracts(Map.of("in",List.of(edge)));
    assertEquals("PACKAGE_PLANNING_PROOF_INVALID",
        assertThrows(IOException.class,() -> planner.resolve(discovery,changed)).getMessage());
    assertEquals(changed, observed.get().inputs());
  }

  @Test void refusesReturnedProofForDifferentValidationAttemptOrMissingContext() throws Exception {
    assertEquals("PLANNING_CONTEXT_REQUIRED", client.bind(USER_HEADER,SPACE,Map.of()).discover(node()).code());
    assertNull(observed.get());
    var planner = client.bind(USER_HEADER,SPACE,Map.of(NODE,CONTEXT));
    var discovery = planner.discover(node()).value();
    behavior.set("OTHER_BASIS");
    assertEquals("PACKAGE_PLANNING_PROOF_INVALID",
        assertThrows(IOException.class,() -> planner.resolve(discovery,new InputContracts(Map.of()))).getMessage());
  }

  @Test void recheckOnlyForFrozenSamplingAndSeparateFromPreviewAndTrial() throws Exception {
    var context = Map.of(NODE, CONTEXT);
    var budget = Duration.ofSeconds(10);
    client.sampling(USER_HEADER, SPACE, context, budget, PACKAGE, null).discover(node());
    String draft = recheck.get();
    assertNotNull(draft);
    client.sampling(USER_HEADER, SPACE, context, budget, PACKAGE, new HashMap<>()).discover(node());
    assertNotNull(recheck.get());
    assertNotEquals(draft, recheck.get());
    client.capture(USER_HEADER, SPACE, context, budget, new HashMap<>()).discover(node());
    assertNull(recheck.get());
    client.bind(USER_HEADER, SPACE, context).discover(node());
    assertNull(recheck.get());
  }

  @Test void doesNotFollowRedirectsOrForwardDelegatedCredentials() {
    behavior.set("REDIRECT");
    var planner = client.bind(USER_HEADER,SPACE,Map.of(NODE,CONTEXT));
    assertThrows(IOException.class,() -> planner.discover(node()));
    assertEquals(0,redirected.get());
  }

  @Test void acceptsTheConfiguredGraphBudgetWhileKeepingAnUpperBound() {
    assertDoesNotThrow(() -> client.bind(USER_HEADER, SPACE, Map.of(NODE, CONTEXT), Duration.ofSeconds(70)));
    assertThrows(IllegalArgumentException.class,
        () -> client.bind(USER_HEADER, SPACE, Map.of(NODE, CONTEXT), Duration.ofSeconds(76)));
  }

  @Test void recordsTheFailingPlanningBoundaryWithoutLoggingCredentialsOrPayload() throws Exception {
    var logger = (Logger) LoggerFactory.getLogger(HttpPackagePlanningClient.class);
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      var planner = client.bind(USER_HEADER, SPACE, Map.of(NODE, CONTEXT), Duration.ofSeconds(5));
      var discovery = planner.discover(node()).value();
      behavior.set("SERVICE_UNAVAILABLE");

      assertThrows(IOException.class, () -> planner.resolve(discovery, new InputContracts(Map.of())));

      var log = events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
      assertTrue(log.stream().anyMatch(message -> message.contains("node=node") && message.contains("phase=RESOLVE")
          && message.contains("status=503") && message.contains("requestId=")), log::toString);
      assertTrue(log.stream().noneMatch(message -> message.contains("opaque-response-content")
          || message.contains(SERVICE_TOKEN) || message.contains(USER_HEADER)), log::toString);
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  private void reply(HttpExchange exchange) throws IOException {
    try (exchange) {
      String raw = new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
      var request = PackagePlanningWire.request(raw);
      observed.set(request);
      var incoming = exchange.getRequestHeaders();
      recheck.set(incoming.getFirst("X-Gewu-Sampling-Recheck"));
      headers.set(incoming.getFirst("Authorization") + "|" + incoming.getFirst("X-Gewu-Service-Authorization"));
      exchange.getResponseHeaders().set("Content-Type","application/json");
      if (behavior.get().equals("REDIRECT")) {
        exchange.getResponseHeaders().set("Location","/should-not-follow");
        exchange.sendResponseHeaders(307,-1);
        return;
      }
      if (behavior.get().equals("SERVICE_UNAVAILABLE")) {
        byte[] body = "opaque-response-content".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(503, body.length);
        exchange.getResponseBody().write(body);
        return;
      }
      var settings = new ConfigurationJsonCodec().canonicalize("{}");
      var ports = new PortShape(List.of());
      var definition = new Definition(settings.json(),settings.fingerprint(),ports);
      var frozen = PackagePlanningWire.discoveryDigest(request.node(),BASIS,definition);
      var result = request.phase() == PlanningWire.Phase.DISCOVER
          ? new Response(PlanningWire.digest(raw),request.phase(),"OK",BASIS,frozen,definition,null,List.of())
          : new Response(PlanningWire.digest(raw),request.phase(),"OK",
              behavior.get().equals("OTHER_BASIS") ? new Basis(BASIS.catalogOperation(),new Identity("other"),PACKAGE) : BASIS,
              frozen,null,resolved(settings,ports),List.of());
      String json = PackagePlanningWire.write(result);
      if (request.phase() == PlanningWire.Phase.RESOLVE) firstResolution.compareAndSet(null,json);
      if (behavior.get().equals("REPLAY")) json = firstResolution.get();
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200,bytes.length);
      exchange.getResponseBody().write(bytes);
    }
  }

  private static LogicalGraph.Node node() {
    return new LogicalGraph.Node(NODE.value(),new GraphPackageBinding(PACKAGE.value(),"test.operator",9007199254740993L),"{}");
  }

  private static ResolvedNode resolved(ConfigurationJsonCodec.Document config,PortShape shape) {
    var demands = new NodeRequirements(new NodeRequirements.Partition(null,null),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event"),false,false),
        new Identity("ordered"),NodeRequirements.AsyncMode.NONE,Set.of(),new Identity("append"),new Identity("default"));
    return new ResolvedNode(NODE,"test.operator",PACKAGE,new ConfigView(config.value()),config.fingerprint(),shape,
        Map.of(),List.of(),demands,Map.of(),Set.of(),List.of());
  }

  private static EventContract measurement() {
    return new EventContract(new Identity("temperature"),Set.of("measurement"),Map.of(),
        new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),Set.of());
  }
}
