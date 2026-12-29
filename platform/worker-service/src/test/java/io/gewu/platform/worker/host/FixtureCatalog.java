package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.zip.*;
import static io.gewu.platform.worker.host.SamplingGraphFixture.*;

/** 共享精确包规划、下载和受控安装回执，测试命令与权威端各自独立。 */
final class FixtureCatalog {
  private final Path root;
  private final Set<String> capabilities;
  private final String profile;
  private final Map<String, byte[]> archives = new LinkedHashMap<>();
  final Map<String, NodeSpec> nodes = new LinkedHashMap<>();
  final Map<Identity, Proof> proofs = new HashMap<>();
  final Map<String, SamplingReservation.Planning> wire = new HashMap<>();
  final List<ExchangeSpec> exchanges = new ArrayList<>();
  final List<Binding> bindings = new ArrayList<>();

  FixtureCatalog(Path root, Set<String> capabilities, String profile) {
    this.root = root;
    this.capabilities = capabilities;
    this.profile = profile;
  }

  /** 复用工作台校验过的原 ZIP 和目录代次，归档内容必须仍等于相应节点的包摘要。 */
  void published(Binding binding, Path archive) throws IOException {
    var bytes = Files.readAllBytes(archive);
    assertEquals(binding.packageDigest(), PackageDigest.ofBytes(bytes).value());
    assertNull(archives.putIfAbsent(binding.packageDigest(), bytes));
    bindings.add(binding);
  }

  HttpServer serve(Command command, String sdk, java.util.function.BooleanSupplier broken) throws IOException {
    String run = command.runId();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    for (var binding : bindings) {
      server.createContext("/internal/package-runs/spaces/plant/references/" + binding.referenceId() + "/material", x -> {
        try (x) {
          var headers = x.getResponseHeaders();
          headers.set("Content-Type", "application/octet-stream");
          headers.set("X-Gewu-Run-Id", run);
          headers.set("X-Gewu-RunSpec-Fingerprint", command.runSpecFingerprint());
          headers.set("X-Gewu-Package-Digest", binding.packageDigest());
          headers.set("X-Gewu-Catalog-Generation", binding.catalogGeneration());
          headers.set("X-Gewu-Validation-Attempt", binding.validationAttemptId());
          headers.set("X-Gewu-Validated-Sdk", sdk);
          byte[] bytes = broken.getAsBoolean() ? new byte[]{1} : archives.get(binding.packageDigest());
          x.sendResponseHeaders(200, bytes.length);
          x.getResponseBody().write(bytes);
        }
      });
    }
    server.start();
    return server;
  }

  void add(String name, Role role, Path file, String raw, ResourceSnapshot resource,
           Map<String, String> inputs, boolean replace) throws Exception {
    addResources(name, role, file, raw, resource == null ? Map.of() : Map.of(resource.resourceId(), resource),
        inputs, replace);
  }

  void addResources(String name, Role role, Path file, String raw, Map<Identity, ResourceSnapshot> resources,
                    Map<String, String> inputs, boolean replace) throws Exception {
    var node = id(name);
    var config = new ConfigurationJsonCodec().canonicalize(raw);
    var bytes = Files.readAllBytes(file);
    if (replace) bytes = AlternatePackage.build(bytes);
    var digest = PackageDigest.ofBytes(bytes);
    if (archives.putIfAbsent(digest.value(), bytes) == null)
      bindings.add(new Binding(name, digest.value(), "1", "validated"));
    var values = new LinkedHashMap<String, List<InputContracts.Binding>>();
    for (var e : new TreeMap<>(inputs).entrySet()) {
      var pair = e.getValue().split("[.]");
      var prior = nodes.get(pair[0]).resolved();
      var edge = id(name + "." + e.getKey());
      var contract = prior.outputContracts().get(pair[1]);
      assertNotNull(contract, e.getValue());
      values.put(e.getKey(), List.of(new InputContracts.Binding(edge, prior.nodeId(), pair[1], contract)));
    }
    var contracts = new InputContracts(values);
    try (var zip = new ZipFile(file.toFile());
         var owner = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory(root, "planner"))) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), owner);
      // 计量包的规划器与运行工厂分离，按同一份包清单和隔离加载器取材。
      var loader = factory.getClass().getClassLoader();
      var typeOfPlanner = Class.forName(manifest.backend().plannerClass(), false, loader).asSubclass(OperatorPlanner.class);
      assertSame(loader, typeOfPlanner.getClassLoader());
      var planner = typeOfPlanner.isInstance(factory) ? (OperatorPlanner) factory
          : typeOfPlanner.getConstructor().newInstance();
      var type = manifest.operatorType();
      var ctx = new ResolveContext(node, REV, resources, capabilities, new ResolveContext.Binding(digest, type, config.fingerprint()));
      var resolved = planner.resolve(ctx, new ConfigView(config.value()), contracts);
      assertTrue(resolved.diagnostics().isEmpty(), resolved.diagnostics().toString());
      var context = new PackagePlanningWire.Context(REV, resources);
      var pin = new PackagePlanningWire.Node(SPACE, node, digest, type, REV, raw, context);
      var basis = new PackagePlanningWire.Basis(id("install"), id("validated"), digest);
      var definition = new PackagePlanningWire.Definition(config.json(), config.fingerprint(),
          ((PortDescriber) planner).describePorts(new ConfigView(config.value())));
      var discovery = PackagePlanningWire.discoveryDigest(pin, basis, definition);
      var request = PackagePlanningWire.write(new PackagePlanningWire.Request(id("resolve"), PlanningWire.Phase.RESOLVE,
          pin, discovery, contracts));
      proofs.put(node, new Proof(definition, request, new PackagePlanningWire.Response(PlanningWire.digest(request),
          PlanningWire.Phase.RESOLVE, "OK", basis, discovery, null, resolved, List.of())));
      var discover = PackagePlanningWire.write(new PackagePlanningWire.Request(id("discover"),
          PlanningWire.Phase.DISCOVER, pin, null, null));
      var discovered = new PackagePlanningWire.Response(PlanningWire.digest(discover), PlanningWire.Phase.DISCOVER,
          "OK", basis, discovery, definition, null, List.of());
      wire.put(name, new SamplingReservation.Planning(discover, PackagePlanningWire.write(discovered),
          request, PackagePlanningWire.write(proofs.get(node).response())));
      nodes.put(name, new NodeSpec(resolved, REV, id("validated"), role,
          role == Role.OPERATOR ? null : new Connector(id(profile), digest),
          PlanningFingerprint.of("node-resource-context-v1", context), resources));

      values.forEach((port, list) -> {
        var b = list.get(0);
        var edge = new EdgeSpec(b.edgeId(), new PortRef(b.upstreamNodeId(), id(b.upstreamPortId())),
            new PortRef(node, id(port)), b.contract());
        var demands = resolved.requirements();
        var mode = demands.partition().keySemantics().equals(b.contract().keySemantics()) ? Mode.FORWARD : Mode.KEY_BY;
        exchanges.add(new ExchangeSpec(b.edgeId(), edge, b.upstreamNodeId(), node, b.edgeId(), b.edgeId(),
            mode, demands.partition(), demands.orderingProfile()));
      });
    }
  }
}
