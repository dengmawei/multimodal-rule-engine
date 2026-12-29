package io.gewu.platform.workbench.preview.trial;

import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.*;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.write;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 仅接纳本次构建的场景制品。目录和用途存在内存中，验证和两阶段规划都在 SDK 子进程完成。 */
final class WindowTrialPackages implements AutoCloseable, PackageGraphClient {
  private final GraphActor actor;
  private static final String SERVICE = "s".repeat(40);
  private static final Duration LIMIT = Duration.ofSeconds(20);
  private final Path root;
  private final ProcessSupervisor supervisor = new ProcessSupervisor();
  private final PlanningProcess process = PlanningProcess.currentExplodedOrPlainJars();
  private final HttpServer server;
  final HttpPackagePlanningClient client;
  private final Map<String, Installed> installed = new TreeMap<>();
  private final Map<String, PortShape> fixedPorts = new HashMap<>();
  private final Map<String, Discovery> discoveries = new HashMap<>();
  final Map<String, TrialCatalog.ProofPair> proofs = new ConcurrentHashMap<>();
  final Map<String, GraphReferenceProof> held = new HashMap<>();
  private record Discovery(String request, String response, Definition definition) {}
  private record Installed(Manifest manifest, byte[] jar, GraphPackageBinding binding, Basis basis, String upload) {}

  WindowTrialPackages(Path root) throws Exception {
    this(root, false);
  }

  WindowTrialPackages(Path root, boolean installedSource) throws Exception {
    this(root, installedSource, null);
  }

  WindowTrialPackages(Path root, boolean installedSource, Path powerDirectory) throws Exception {
    this(root, installedSource, powerDirectory, null);
  }

  static WindowTrialPackages alarm(Path root) throws Exception {
    return new WindowTrialPackages(root, true, null, ScenarioForms.Kind.ALARM);
  }

  static WindowTrialPackages meter(Path root) throws Exception {
    return new WindowTrialPackages(root, true, null, ScenarioForms.Kind.METER);
  }

  static WindowTrialPackages temperature(Path root) throws Exception {
    return new WindowTrialPackages(root, true, null, ScenarioForms.Kind.REALTIME);
  }

  GraphActor actor() { return actor; }

  static final Set<String> METER_CAPS = Set.of("KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1", "PORT_DISCOVERY_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP", "MANAGED_CALLBACKS_V2.EVENT.RUNTIME_CLOCK.VALUE.MAP");

  static final Set<String> ALARM_CAPS = Set.of("KEYED_STATE_V1", "STAGE_EXCHANGE_TIME_V1", "PORT_DISCOVERY_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP");

  private WindowTrialPackages(Path root, boolean installedSource, Path powerDirectory, ScenarioForms.Kind kind) throws Exception {
    this.root = root;
    actor = kind == ScenarioForms.Kind.REALTIME
        ? new GraphActor("tenant", "org", "plant-a", "tester", "service", Long.MAX_VALUE, true) : ACTOR;
    if (kind == ScenarioForms.Kind.REALTIME) {
      for (var name : List.of("point-input", "member-association", "set-mean", "result-output"))
        install(Path.of("../operator-examples/group-temperature/target/packages", name + "-1.0.0.zip"),
            "gewu." + name.replace('-', '.'));
    } else if (kind == ScenarioForms.Kind.METER) {
      for (var name : List.of("counter-source", "meter-delta", "interval-report")) {
        var module = name.equals("interval-report") ? "meter-shift" : "measurement-change";
        install(Path.of("../operator-examples", module, "target/packages", "gewu-" + name + "-1.0.0.zip"),
            "gewu.industrial." + name);
      }
    } else if (kind == ScenarioForms.Kind.ALARM) {
      var modules = List.of("sustained-alarm", "condition-routing", "sustained-alarm", "event-count", "event-count");
      var names = List.of("group-temperature-snapshot", "named-condition", "sustained-alarm", "alarm-event-mapping", "event-count");
      for (int i = 0; i < names.size(); i++)
        install(Path.of("../operator-examples", modules.get(i), "target/packages", names.get(i) + "-1.0.0.zip"),
            io.gewu.platform.plan.AlarmPlan.TYPES.get(i));
    } else if (powerDirectory != null) {
      for (var name : List.of("power-reading", "power-integral"))
        install(powerDirectory.resolve("gewu-" + name + "-1.0.0.zip"), "gewu.industrial." + name);
    } else {
      installWindow(installedSource);
    }
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/internal/package-planning/spaces/" + actor.spaceId() + "/nodes", this::reply);
    var settings = new Properties();
    settings.setProperty("package-service-url", "http://127.0.0.1:" + server.getAddress().getPort());
    client = new HttpPackagePlanningClient(new PackageServiceLocator(settings, null), SERVICE, Duration.ofSeconds(30));
    server.start();
  }

  private void installWindow(boolean installedSource) throws Exception {
    if (installedSource) install(Path.of("../operator-examples/window-aggregation/target/packages/window-reading-1.0.0.zip"),
        WindowSourceDirectory.TYPE);
    else install(sourcePackage(), WindowReadingSource.TYPE);
    for (var name : List.of("window-statistics", "same-window")) {
      install(Path.of("../operator-examples/window-aggregation/target/packages/" + name + "-1.0.0.zip"),
          "gewu.industrial." + name);
    }
  }

  public void close() { server.stop(0); }

  private static byte[] zip(Map<String, byte[]> entries) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var archive = new ZipOutputStream(bytes)) {
      for (var entry : new TreeMap<>(entries).entrySet()) {
        var file = new ZipEntry(entry.getKey());
        file.setTimeLocal(LocalDateTime.of(2026, 1, 1, 0, 0));
        archive.putNextEntry(file);
        archive.write(entry.getValue());
        archive.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  private Path sourcePackage() throws IOException {
    var type = WindowReadingSource.TYPE;
    var entry = WindowReadingSource.class.getName();
    var path = entry.replace('.', '/') + ".class";
    var manifest = """
        {"packageFormatVersion":"1.1-candidate","packageId":"test-window-reading","packageVersion":"1.0.0",
         "operatorType":"%s","displayName":"隔离窗口样本","definition":"definition.json",
         "compatibility":{"backendSdkMajor":1,"frontendBridgeMajor":1,"javaRelease":17,"contractProfile":"wp01-candidate-1"},
         "configSchema":"schemas/config.schema.json","providedCapabilities":["PORT_DISCOVERY_V1"],"requiredCapabilities":[],
         "backend":{"mode":"java-plugin","entryJar":"backend/operator.jar","plannerClass":"%s","factoryClass":"%s"},
         "frontend":{"mode":"iframe","entry":"frontend/index.html","previewContextProfile":"PACKAGE_PREVIEW_V1",
                     "requestedCapabilities":["config.validate"]}}
        """.formatted(type, entry, entry);
    try (var body = WindowReadingSource.class.getResourceAsStream("/" + path)) {
      var archive = zip(Map.of("manifest.json", manifest.getBytes(UTF_8),
          "definition.json", write(Map.of("operatorType", type)).getBytes(UTF_8),
          "schemas/config.schema.json", write(Map.of("type", "object", "additionalProperties", false)).getBytes(UTF_8),
          "frontend/index.html", "<!doctype html><title>隔离测试</title>".getBytes(UTF_8),
          "backend/operator.jar", zip(Map.of(path, Objects.requireNonNull(body).readAllBytes()))));
      return Files.write(Path.of("target/test-window-reading.zip"), archive);
    }
  }

  private static Identity nextId() { return new Identity(UUID.randomUUID().toString()); }

  private VerificationRequest stage(Path dir, Manifest manifest, PackageDigest digest, byte[] jar, Identity attempt)
      throws IOException {
    Files.write(dir.resolve("plugin.jar"), jar);
    return new VerificationRequest(attempt, new Identity(actor.spaceId()), digest, process.sdkDigest(),
        PackageDigest.ofBytes(VerificationRequest.PROFILE_ID.getBytes(UTF_8)), manifest.backend().plannerClass(),
        manifest.backend().factoryClass(), List.of(new VerificationRequest.Jar("plugin.jar", PackageDigest.ofBytes(jar),
            jar.length)));
  }

  private void install(Path archive, String type) throws Exception {
    var digest = PackageDigest.ofBytes(Files.readAllBytes(archive));
    var upload = nextId();
    var file = Files.copy(archive, root.resolve(digest.value().substring(7) + ".zip"));
    assertEquals(digest, PackageDigest.ofBytes(Files.readAllBytes(file)));
    try (var zip = new ZipFile(file.toFile())) {
      var manifest = new ManifestJsonCodec().read(new String(zip.getInputStream(zip.getEntry("manifest.json"))
          .readAllBytes(), UTF_8));
      assertEquals(type, manifest.operatorType());
      if (!manifest.providedCapabilities().contains("PORT_DISCOVERY_V1")) {
        var definition = zip.getInputStream(zip.getEntry(manifest.definition().value())).readAllBytes();
        fixedPorts.put(type, new PlanningDefinitionCodec().read(new String(definition, UTF_8), type, false).fixedPorts());
      }
      var jar = zip.getInputStream(zip.getEntry(manifest.backend().entryJar().value())).readAllBytes();
      var dir = Files.createTempDirectory(root, "verify");
      var request = stage(dir, manifest, digest, jar, nextId());
      var observation = supervisor.start(dir, request, LIMIT);
      while (observation.state() == ProcessSupervisor.State.RUNNING) {
        Thread.sleep(30);
        observation = supervisor.query(dir);
      }
      assertTrue(observation.successful(), observation::toString);
      var verified = observation.result();
      assertEquals(request.attemptId(), verified.attemptId());
      assertEquals(digest, verified.packageDigest());
      var inventory = PackageDigest.ofBytes(write(request.jars()).getBytes(UTF_8));
      var basis = new Basis(nextId(), verified.attemptId(), inventory);
      assertNull(installed.put(type, new Installed(manifest, jar, new GraphPackageBinding(digest.value(), type, 1),
          basis, upload.value())));
    }
  }

  Map<String, String> digests() {
    var result = new TreeMap<String, String>();
    installed.forEach((key, row) -> result.put(key, row.binding().digest()));
    return result;
  }

  /** 测试目录只投影已验证的原包，页面重读使用同一安装身份和代次。 */
  List<Map<String, String>> catalog() {
    return installed.values().stream().map(item -> Map.of(
        "packageId", item.manifest().packageId(), "packageVersion", item.manifest().packageVersion(),
        "operatorType", item.manifest().operatorType(), "packageDigest", item.binding().digest(),
        "operationId", item.upload(), "catalogGeneration", Long.toString(item.binding().generation()),
        "state", "AVAILABLE", "selection", "LISTED")).toList();
  }

  GraphPackageBinding source() {
    if (installed.containsKey("gewu.industrial.counter-source")) return installed.get("gewu.industrial.counter-source").binding();
    if (installed.containsKey("alarm.sustained")) return installed.get("gewu.industrial.group-temperature-snapshot").binding();
    return installed.getOrDefault(WindowSourceDirectory.TYPE, installed.get(WindowReadingSource.TYPE)).binding();
  }

  private Installed exact(GraphPackageBinding binding) {
    var material = installed.get(binding.operatorType());
    if (material == null || !material.binding().equals(binding))
      throw new GraphException("CATALOG_GENERATION_CONFLICT", 409);
    return material;
  }

  private void reply(HttpExchange http) throws IOException {
    try (http) {
      authorize(http.getRequestHeaders().getFirst("Authorization"), actor.spaceId());
      assertEquals("Bearer " + SERVICE, http.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"));
      var raw = new String(http.getRequestBody().readAllBytes(), UTF_8);
      var body = plan(raw).getBytes(UTF_8);
      http.getResponseHeaders().set("Content-Type", "application/json");
      http.sendResponseHeaders(200, body.length);
      http.getResponseBody().write(body);
    } catch (Exception | AssertionError failure) {
      failure.printStackTrace();
      throw new IOException(failure);
    }
  }

  private String plan(String raw) throws Exception {
    var request = PackagePlanningWire.request(raw);
    var node = request.node();
    assertEquals(actor.spaceId(), node.spaceId().value());
    var key = node.nodeId().value();
    var material = exact(new GraphPackageBinding(node.packageDigest().value(), node.operatorType(),
        Long.parseLong(node.catalogGeneration().value())));
    var config = new ConfigurationJsonCodec().canonicalize(node.configJson());
    var available = new HashSet<>(installed.containsKey("gewu.industrial.counter-source") ? METER_CAPS
        : installed.containsKey("alarm.sustained") ? ALARM_CAPS : TrialPlan.CAPS);
    available.removeIf(cap -> cap.startsWith(ManagedProfile.PREFIX)
        && !material.manifest().providedCapabilities().contains(cap));
    var context = new ResolveContext(node.nodeId(), node.context().revision(), node.context().resources(), available);
    var attempt = nextId();
    var command = PlanningWire.Request.discover(attempt, node.packageDigest(), node.operatorType(), config, context,
        fixedPorts.get(node.operatorType()));
    var discover = request.phase() == PlanningWire.Phase.DISCOVER;
    var first = discoveries.get(key);
    if (!discover) {
      assertEquals(node, PackagePlanningWire.request(first.request()).node());
      assertEquals(request.discoveryDigest(), PackagePlanningWire.response(first.response()).discoveryDigest());
      command = command.resolve(attempt, first.definition().ports(), request.inputs());
    }

    var dir = Files.createTempDirectory(root, "plan");
    var staged = stage(dir, material.manifest(), node.packageDigest(), material.jar(), attempt);
    var result = process.run(dir, staged, command, LIMIT);
    assertEquals("OK", result.code(), result::toString);
    if (!discover) assertNull(SamplingChecks.nodeMismatch(material.manifest(), result.resolved(), available));
    var definition = discover ? new Definition(config.json(), config.fingerprint(), result.ports()) : first.definition();
    var digest = PackagePlanningWire.discoveryDigest(node, material.basis(), definition);
    var reply = PackagePlanningWire.write(new Response(PlanningWire.digest(raw), result.phase(), result.code(),
        material.basis(), digest, discover ? definition : null, result.resolved(), result.diagnostics()));
    if (discover) discoveries.put(key, new Discovery(raw, reply, definition));
    else proofs.put(key, new TrialCatalog.ProofPair(first.request(), first.response(), raw, reply));
    return reply;
  }

  public String serviceActor() { return actor.serviceActor(); }

  public GraphActor authorize(String bearer, String space) {
    if (!AUTH.equals(bearer) || !actor.spaceId().equals(space)) throw new GraphException("ACCESS_DENIED", 403);
    return actor;
  }

  public GraphReferenceProof acquire(String bearer, GraphSaveIntent intent, GraphSaveReference ref) {
    assertEquals(authorize(bearer, intent.spaceId()), intent.actor());
    assertEquals(intent.operationId(), ref.operationId());
    var material = exact(ref.binding());
    var basis = material.basis();
    assertTrue(proofs.values().stream().anyMatch(pair -> {
      var reply = PackagePlanningWire.response(pair.resolved());
      return reply.basis().equals(basis) && reply.resolved().packageDigest().value().equals(ref.digest());
    }));
    var proof = new GraphReferenceProof(ref.referenceId(), intent.spaceId(), intent.graphId(), ref.digest(),
        ref.operatorType(), ref.generation(), basis.catalogOperation().value(), material.upload(),
        basis.validationAttempt().value(), "ACTIVE");
    assertNull(held.putIfAbsent(ref.referenceId(), proof));
    return get(intent, ref);
  }

  public GraphReferenceProof get(GraphSaveIntent intent, GraphSaveReference ref) {
    var existing = held.get(ref.referenceId());
    if (existing != null) existing.matches(intent, ref);
    return existing;
  }

  public CloseProof close(GraphSaveIntent intent, GraphSaveReference ref) {
    throw new AssertionError("已提交包用途不应释放");
  }
}
