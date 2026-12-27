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
import tools.jackson.databind.json.JsonMapper;

/** 受控目录使用本轮 ZIP 的真实规划器和工厂。模拟安装回执、资源授权和取材服务，实际执行准入编译及下载校验。 */
public final class SamplingGraphFixture implements AutoCloseable {
  static final JsonMapper JSON = new JsonMapper();
  static final Path EXAMPLES = Path.of("../operator-examples");
  static final Revision REV = new Revision("1");
  static final Identity SPACE = id("plant");
  static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1", "KEYED_STATE_V1",
      "BOUNDED_MAP_STATE_V1", "MANAGED_VALUE_STATE_V1");
  final Path root;
  final Map<String, byte[]> archives = new LinkedHashMap<>();
  final Map<String, NodeSpec> nodes = new LinkedHashMap<>();
  final Map<Identity, Proof> proofs = new HashMap<>();
  final Map<String, SamplingReservation.Planning> wire = new HashMap<>();
  private Target target;
  final List<ExchangeSpec> exchanges = new ArrayList<>();
  final List<Binding> bindings = new ArrayList<>();
  final HttpServer server;
  final Command command;
  final Compiled compiled;
  final PartitionRoutes.Scope scope;
  public final MultiRoleSnapshot assets;
  public final PartitionRoutes routes;
  public final List<Partition> partitions;
  public final List<String> trace = new ArrayList<>();
  public volatile boolean corrupt;

  public static Identity id(String value) { return new Identity(value); }

  public SamplingGraphFixture(Path root, Identity origin, String run, boolean temperature, boolean replace)
      throws Exception {
    this(root, origin, run, temperature, replace, false);
  }

  public SamplingGraphFixture(Path root, Identity origin, String run, boolean temperature, boolean replace,
                              boolean includePoint) throws Exception {
    this.root = root;
    scope = new PartitionRoutes.Scope(SPACE, id(run), id("v1"));
    assets = assets(origin, temperature);
    var field = EXAMPLES.resolve("field-calculation");
    var members = EXAMPLES.resolve("member-aggregation");
    var config = JSON.readTree(Files.readString(field.resolve("package/examples.json")));
    var stats = JSON.readTree(Files.readString(members.resolve("package/examples.json")));
    var source = field.resolve("target/packages/asset-input-2.0.0.zip");
    var relation = members.resolve("target/packages/relation-group-3.0.0.zip");
    try (var loader = new URLClassLoader(new URL[]{field.resolve("target/classes").toUri().toURL(),
        members.resolve("target/classes").toUri().toURL()}, getClass().getClassLoader())) {
      var snapshot = (ResourceSnapshot) loader.loadClass("io.gewu.examples.fields.FrozenAssets")
          .getMethod("project", MultiRoleSnapshot.class, Set.class).invoke(null, assets, Set.of("readPoints"));
      add("source", Role.SOURCE, source, temperature
          ? "{\"snapshot\":\"G1\",\"roles\":[{\"id\":\"temp\",\"unit\":\"℃\"}]}"
          : config.get("asset-input").toString(), snapshot, Map.of(), false);
      if (temperature) {
        var edge = loader.loadClass("io.gewu.examples.members.FrozenRelation$Edge")
            .getConstructor(Identity.class, Identity.class);
        var rights = new AssetBindingSnapshot.ReadScope(SPACE, Set.of(id("G1")));
        var roster = (ResourceSnapshot) loader.loadClass("io.gewu.examples.members.FrozenRelation")
            .getMethod("project", Identity.class, AssetBindingSnapshot.ReadScope.class, MultiRoleSnapshot.class,
                Collection.class, Map.class).invoke(null, id("membership"), rights, assets,
                List.of(edge.newInstance(id("D1"), id("G1")), edge.newInstance(id("D2"), id("G1"))), Map.of());
        add("join", Role.OPERATOR, relation, stats.get("relation-group").toString(), roster,
            Map.of("member", "source.temp"), false);
        add("stats", Role.OPERATOR, members.resolve("target/packages/set-statistics-3.0.0.zip"),
            stats.get("mean-count").toString(), roster, Map.of("members", "join.members"), false);
      } else {
        add("join", Role.OPERATOR, field.resolve("target/packages/same-asset-2.0.0.zip"),
            config.get("same-asset").toString(), null, Map.of("inlet", "source.inlet", "outlet", "source.outlet"), false);
        add("calc", Role.OPERATOR, field.resolve("target/packages/field-arithmetic-2.0.0.zip"),
            config.get("field-arithmetic").toString(), null, Map.of("input", "join.row"), replace);
      }
    }
    sink("each", temperature, "\"publish\":\"EVERY_RESULT\"");
    if (!temperature && !replace) {
      sink("change", false, "\"publish\":\"ON_CHANGE\",\"compare\":[\"value\"]");
      sink("period", false, "\"publish\":\"PERIODIC\",\"periodMillis\":5000");
    }
    if (includePoint) sink("point", false, "\"publish\":\"EVERY_RESULT\"");
    compiled = compile();
    var frozen = ExecutionPlanCodec.freeze(compiled.graph());
    var digest = frozen.digest().value();
    command = new Command("prepare", "worker", "session", SPACE.value(), run, run, "graph", "1",
        WorkerPreparation.fingerprint("graph", "1", digest), digest, frozen.payload(), bindings);
    routes = new PartitionRoutes(Map.of(scope, compiled.partitions()));
    partitions = nodes.keySet().stream().map(this::partition).toList();
    String sdk = LocalSdkBinding.fingerprint(root).value();
    trace.add(run + " sdk=" + sdk + " frozen=" + digest + " admission=" + compiled.fingerprint().value());
    for (var binding : bindings) trace.add(binding.referenceId() + "=" + binding.packageDigest());

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    for (var binding : bindings) {
      server.createContext("/internal/package-runs/spaces/plant/references/" + binding.referenceId() + "/material", x -> {
        try (x) {
          var headers = x.getResponseHeaders();
          headers.set("Content-Type", "application/octet-stream");
          headers.set("X-Gewu-Run-Id", run);
          headers.set("X-Gewu-RunSpec-Fingerprint", command.runSpecFingerprint());
          headers.set("X-Gewu-Package-Digest", binding.packageDigest());
          headers.set("X-Gewu-Catalog-Generation", "1");
          headers.set("X-Gewu-Validation-Attempt", "validated");
          headers.set("X-Gewu-Validated-Sdk", sdk);
          byte[] bytes = corrupt ? new byte[]{1} : archives.get(binding.packageDigest());
          x.sendResponseHeaders(200, bytes.length);
          x.getResponseBody().write(bytes);
        }
      });
    }
    server.start();
  }

  public Partition partition(String stage) {
    return new Partition(scope.space(), scope.run(), scope.version(), id(stage), id("p0"));
  }

  public SamplingGraph openRuntime(Collection<RuntimeSamplingStage.Binding> local) throws Exception {
    var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
    return SamplingGraph.openRuntime(root, client, command, compiled, routes, local);
  }

  public PackageDigest digest(String stage) { return nodes.get(stage).resolved().packageDigest(); }

  PackageMaterialClient materials() {
    return new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
  }

  public SamplingReservation.Reserve request() throws Exception {
    var layout = compiled.partitions();
    var host = new IdentityProof(command.workerId(), command.sessionId(), LocalSdkBinding.fingerprint(root).value());
    return new SamplingReservation.Reserve(host, command, scope.version(), SamplingFrameCodec.format(host.sdkDigest()),
        compiled.fingerprint(), layout.digest(), layout.payload(), wire, assets.ref(),
        new AssetBindingSnapshotJsonCodec().writeRoles(assets), target);
  }

  public RuntimeSamplingSession prepare(io.gewu.platform.worker.application.PreparationLedger ledger,
      io.gewu.platform.worker.commit.RuntimeAccess.Control control, RuntimeSamplingSession.Limits limits) throws Exception {
    var client = materials();
    var loader = new PassiveOperatorLoader(root, client, null, ledger.identity().sdkDigest());
    ledger.prepare(command.commandId(), command.sessionId(), command.runId(), command.digest(), () -> loader.open(command));
    ledger.prepareUnits(command);
    return new RuntimeSamplingSession(ledger, root, client, limits, CAPS, control);
  }

  public SamplingGraph open(int epoch) throws Exception {
    var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(10));
    var permits = partitions.stream().map(p -> new Permit(p, epoch, id("writer-" + epoch))).toList();
    return SamplingGraph.open(root, client, command, compiled, routes, permits,
        permit -> assertTrue(permits.contains(permit)));
  }

  @Override public void close() { server.stop(0); }

  private static MultiRoleSnapshot assets(Identity origin, boolean temperature) {
    var ref = new StreamRef(SPACE, origin, id("pumps"), REV, REV);
    var fields = new ArrayList<PointField>();
    var templates = new HashMap<Identity, AssetBindingSnapshot.TemplatePoint>();
    var roster = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var links = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    for (var name : temperature ? List.of("temp") : List.of("inlet", "outlet")) {
      var unit = temperature ? "℃" : "MPa";
      var type = ValueType.Primitive.FLOAT64;
      fields.add(new PointField("properties." + name, id(name), type, unit));
      templates.put(id(name), new AssetBindingSnapshot.TemplatePoint(id("pump." + name), id(name), type, unit));
    }
    for (var asset : temperature ? List.of("D1", "D2") : List.of("P101")) {
      roster.put(id(asset), new MultiRoleSnapshot.Member(id("pump"), Map.of()));
      var points = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (var field : fields) {
        var point = asset + "." + field.pointCode().value();
        var binding = new AssetBindingSnapshot.Binding(id("raw." + point), id("device." + asset),
            field.fieldPath(), id(point), REV);
        points.put(field.pointCode(), new MultiRoleSnapshot.RoleBinding(ref, binding));
      }
      links.put(id(asset), points);
    }
    return new AssetBindingSnapshotJsonCodec().freezeRoles(SPACE, id("G1"), REV,
        new MultiRoleSnapshot.Content(Set.of(new DataStreamContract(1, ref, fields)), templates, Map.of(), roster, links));
  }

  private void sink(String name, boolean temperature, String policy) throws Exception {
    String from = temperature ? "stats" : "calc";
    String spec = "{\"type\":\"FLOAT64\",\"unit\":\"" + (temperature ? "℃" : "MPa") + "\"}";
    String kind = name.equals("point") ? "POINT" : "HTTP";
    var target = new ConfigurationJsonCodec().canonicalize("""
        {"spaceId":"plant","objectId":"%s","bindingRevision":"7","kind":"%s","fields":{"value":%s}}
        """.formatted(temperature ? "G1" : "P101", kind, spec));
    var resource = new ResourceSnapshot(id(name), ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        target.fingerprint(), target.value(), Set.of(name.equals("point") ? "point.write" : "result.publish"));
    add(name, Role.SINK, EXAMPLES.resolve("result-output/target/result-output.zip"), """
        {"sourceNode":"%s","sourcePort":"row","structure":"ROW","ruleVersion":"v1","target":"%s","kind":"%s",
         "bindingRevision":"7",%s,"fields":[{"source":"%s","name":"value","spec":%s}]}
        """.formatted(from, name, kind, policy, temperature ? "mean" : "dp", spec), resource, Map.of("result", from + ".row"), false);
  }

  private void add(String name, Role role, Path file, String raw, ResourceSnapshot resource,
                   Map<String, String> inputs, boolean replace) throws Exception {
    var node = id(name);
    var resources = resource == null ? Map.<Identity, ResourceSnapshot>of() : Map.of(resource.resourceId(), resource);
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
      var planner = (OperatorPlanner) factory;
      var type = manifest.operatorType();
      var ctx = new ResolveContext(node, REV, resources, CAPS, new ResolveContext.Binding(digest, type, config.fingerprint()));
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
          role == Role.OPERATOR ? null : new Connector(id("sampling"), digest),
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

  private Compiled compile() {
    var stages = new ArrayList<StageSpec>();
    var layouts = new ArrayList<PartitionPlanner.Stage>();
    var formats = new HashSet<Format>();
    for (var spec : nodes.values()) {
      var node = spec.resolved();
      var key = node.nodeId();
      var req = node.requirements();
      node.stateDescriptors().forEach(s -> formats.add(new Format(s.kind(), s.codecId(), s.stateFormatVersion())));
      var in = exchanges.stream().filter(e -> e.toStage().equals(key))
          .map(e -> new PortMapping(e.inputStagePort(), e.edge().to(), e.edge().edgeId())).toList();
      var out = exchanges.stream().filter(e -> e.fromStage().equals(key))
          .map(e -> new PortMapping(e.outputStagePort(), e.edge().from(), e.edge().edgeId())).toList();
      stages.add(new StageSpec(key, List.of(key), spec.role(), req, in, out, List.of()));
      var keys = req.partition().keyDomain().equals(id("group")) ? Set.of(id("G1")) : assets.content().members().keySet();
      var caps = CAPS.stream().map(Identity::new).toList();
      layouts.add(new PartitionPlanner.Stage(key, req.partition(), req.orderingProfile(), caps,
          List.of(new PartitionPlanner.Budget(65536, 64, caps)), null,
          keys.stream().map(k -> new PartitionPlanner.Member(k, 16384, 1, null)).toList()));
    }
    var fingerprint = PlanningFingerprint.of("graph-sample", List.of(
        nodes.values().stream().map(NodeSpec::resolved).toList(), WorkerPreparationCodec.write(exchanges)));
    var plan = new ExecutionPlan(id("sampling"), fingerprint, fingerprint, fingerprint,
        List.copyOf(nodes.values()), stages, exchanges, List.of());
    var request = PartitionPlanner.Request.forSampling(plan, null, 2, 2, layouts);
    target = new Target(CAPS, formats, Set.of(id("default"), id("standard")), Map.of(), Set.of(), true);
    var resources = new Assets(new AssetResourceRef.ReadScope(SPACE, Set.of()), Map.of(), Map.of());
    return OperatorPlanAdmission.compile(plan, proofs, target, resources, request, PartitionPlanner.Strategy.STABLE);
  }
}
