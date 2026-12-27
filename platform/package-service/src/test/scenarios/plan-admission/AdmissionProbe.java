import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.sdk.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 仅供临时回环环境，按两次 HTTP 实际字节冻结。测试宿主不直接调用插件或构造解析结果。 */
public final class AdmissionProbe {
  final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build();
  final URI endpoint;
  final Identity space;
  final Path samples;
  final Assets assets;
  final AssetResourceRef scope, calendar;
  final Map<Identity, ResourceSnapshot> shiftResources, counterResources;
  final Pin old, delta, ports;
  final List<String> expectedReads = new ArrayList<>();
  int reads;
  record Pin(String type, PackageDigest digest, Revision generation) {}
  record Step(Node pin, Proof proof) {
    ResolvedNode resolved() { return proof.response().resolved(); }
    Identity id() { return pin.nodeId(); }
  }

  static Identity id(String value) { return new Identity(value); }
  static PackageDigest digest(String text) { return PackageDigest.ofBytes(text.getBytes(StandardCharsets.UTF_8)); }
  static void require(boolean valid, String reason) { if (!valid) throw new AssertionError(reason); }
  static Identity requestId() { return id(UUID.randomUUID().toString()); }

  AdmissionProbe(String[] args) throws IOException {
    space = id(args[1]);
    endpoint = URI.create("http://127.0.0.1:" + Integer.parseInt(args[0]) + "/internal/package-planning/spaces/" + space.value() + "/nodes");
    samples = Path.of(args[2]);
    old = new Pin("asset.periodic", new PackageDigest(args[3]), new Revision(args[4]));
    delta = new Pin("gewu.industrial.meter-delta", new PackageDigest(args[5]), new Revision(args[6]));
    ports = new Pin("scenario.ports", new PackageDigest(args[7]), new Revision(args[8]));

    // 仅消费经控制服务授权并逐个 GET 回读的精确正文。差值包读取规范版计量原文。
    scope = new AssetResourceRef(space, AssetResourceRef.Kind.METERING_SCOPE, id("workshop"), new Revision("1"));
    calendar = new AssetResourceRef(space, AssetResourceRef.Kind.PRODUCTION_CALENDAR, id("line"), new Revision("3"));
    var documents = Map.of(scope, Files.readString(Path.of("scope.json")), calendar, Files.readString(Path.of("calendar-v3.json")));
    assets = new Assets(new AssetResourceRef.ReadScope(space, documents.keySet()), documents, Map.of());
    var codec = new MeteringResourceJsonCodec();
    String canonical = codec.writeScope(codec.readScope(documents.get(scope), scope, assets.access()));
    counterResources = Map.of(scope.resourceId(), snapshot(scope, canonical, ResourceSnapshot.Kind.EXTERNAL_RESOURCE, "read"));
    shiftResources = Map.of(scope.resourceId(), snapshot(scope, documents.get(scope), ResourceSnapshot.Kind.RELATION, "readMetering"),
        calendar.resourceId(), snapshot(calendar, documents.get(calendar), ResourceSnapshot.Kind.CALENDAR, "readCalendar"));
  }

  static ResourceSnapshot snapshot(AssetResourceRef ref, String body, ResourceSnapshot.Kind kind, String action) {
    return new ResourceSnapshot(ref.resourceId(), kind, digest(body),
        new ConfigurationJsonCodec().canonicalize(body).value(), Set.of(action));
  }

  String send(String raw, boolean delegate, int status) throws Exception {
    var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(35))
        .header("Content-Type", "application/json").header("Authorization", "Bearer " + System.getenv("AUTHOR"));
    if (delegate) request.header("X-Gewu-Service-Authorization", "Bearer " + System.getenv("SERVICE"));
    var reply = http.send(request.POST(HttpRequest.BodyPublishers.ofString(raw)).build(),
        HttpResponse.BodyHandlers.ofByteArray());
    require(status == reply.statusCode(), "unexpected planning HTTP " + reply.statusCode());
    if (status == 200) reads++;
    return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(reply.body())).toString();
  }

  void rejectHttp(String raw, boolean delegate, int status, String code) throws Exception {
    var error = new TransportJsonCodec().read(send(raw, delegate, status), Diagnostic.class);
    require(error.phase() == Diagnostic.Phase.PLANNING && error.severity() == Diagnostic.Severity.ERROR
        && code.equals(error.code()), "unexpected planning rejection " + error.code());
    System.out.println("PASS HTTP " + status + " " + code);
  }

  String discover(Node node) {
    return PackagePlanningWire.write(new Request(requestId(), PlanningWire.Phase.DISCOVER, node, null, null));
  }

  Step resolve(String name, Pin pin, String config, Map<Identity, ResourceSnapshot> resources, Step upstream) throws Exception {
    var node = new Node(space, id(name), pin.digest(), pin.type(), pin.generation(), config, new Context(new Revision("1"), resources));
    String first = discover(node);
    String discovery = send(first, true, 200);
    var result = PackagePlanningWire.response(discovery);
    require(result.code().equals("OK"), name + " discover " + result.code());
    var inputs = new HashMap<String, List<InputContracts.Binding>>();
    if (upstream != null) {
      var input = new InputContracts.Binding(id("to-" + name), upstream.id(), "out",
          upstream.resolved().outputContracts().get("out"));
      inputs.put(pin == old ? "inlet" : "in", List.of(input));
    }
    String second = PackagePlanningWire.write(new Request(requestId(), PlanningWire.Phase.RESOLVE, node,
        result.discoveryDigest(), new InputContracts(inputs)));
    String response = send(second, true, 200);
    var resolved = PackagePlanningWire.response(response);
    require(resolved.code().equals("OK"), name + " resolve " + resolved.code());
    var proof = Proof.capture(first, discovery, second, response);
    require(proof.response().resolved().packageDigest().equals(pin.digest()), "wrong ZIP " + name);
    System.out.println("PASS RPC " + name + " " + result.requestDigest().value() + " " + digest(discovery).value()
        + " " + resolved.requestDigest().value() + " " + digest(response).value());
    var basis = result.basis();
    String evidence = String.join("\t", pin.digest().value(), pin.generation().value(), basis.catalogOperation().value(),
        basis.validationAttempt().value(), basis.inventoryDigest().value());
    expectedReads.add(evidence);
    expectedReads.add(evidence);
    if (pin == delta) {
      reject("DISCOVERY_PROOF_MISMATCH", "/nodes/delta/requestDigest",
          () -> Proof.capture(first + " ", discovery, second, response));
      reject("RESOLUTION_PROOF_MISMATCH", "/nodes/delta/requestDigest",
          () -> Proof.capture(first, discovery, second + " ", response));
      var stale = PackagePlanningWire.write(new Request(requestId(), PlanningWire.Phase.RESOLVE, node,
          digest("stale"), new InputContracts(inputs)));
      String changed = send(stale, true, 200);
      reject("PLANNING_DISCOVERY_CHANGED", "/nodes/delta/discoveryDigest",
          () -> Proof.capture(first, discovery, stale, changed));
      expectedReads.add(evidence);
      rejectHttp(first, false, 403, "FORBIDDEN");
      var wrong = new Node(space, node.nodeId(), pin.digest(), pin.type(), new Revision("900000"),
          config, node.context());
      rejectHttp(discover(wrong), true, 409, "CATALOG_GENERATION_CONFLICT");
      var missing = new Node(space, node.nodeId(), digest("missing"), pin.type(), pin.generation(), config, node.context());
      rejectHttp(discover(missing), true, 403, "PLUGIN_NOT_TRUSTED");
      var absent = new Node(space, node.nodeId(), digest("trusted-but-uninstalled"), pin.type(),
          pin.generation(), config, node.context());
      rejectHttp(discover(absent), true, 404, "CATALOG_NOT_FOUND");
      var swapped = new Node(space, node.nodeId(), old.digest(), pin.type(), old.generation(), config, node.context());
      rejectHttp(discover(swapped), true, 409, "OPERATOR_TYPE_MISMATCH");
    }
    return new Step(node, proof);
  }

  static void reject(String code, String pointer, Runnable action) {
    try {
      action.run();
      throw new AssertionError("expected " + code);
    } catch (Rejected rejected) {
      require(code.equals(rejected.getMessage()) && pointer.equals(rejected.pointer()),
          rejected.getMessage() + " at " + rejected.pointer());
      System.out.println("PASS reject " + code + " " + pointer);
    }
  }

  /** 一节点一阶段。连线契约来自前一个真实解析回执，成员和目标能力由本次验证场景独立给定。 */
  Compiled compile(List<Step> steps, List<String> members, boolean supported, Assets frozen) {
    var proofs = new LinkedHashMap<Identity, Proof>();
    var nodes = new ArrayList<NodeSpec>();
    var stages = new ArrayList<StageSpec>();
    var exchanges = new ArrayList<ExchangeSpec>();
    var placement = new ArrayList<PartitionPlanner.Stage>();
    var links = new ArrayList<PartitionPlanner.Exchange>();
    var progress = new HashMap<Identity, RuntimeWindow.ProgressSource>();
    var caps = new HashSet<>(List.of("PORT_DISCOVERY_V1", "SAMPLING_GROUP_V1", "KEYED_STATE_V1", "BOUNDED_MAP_STATE_V1",
        "EVENT_TIME_TIMER_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW"));
    if (supported) caps.add("MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE.MAP");
    for (int i = 0; i < steps.size(); i++) {
      var step = steps.get(i);
      var n = step.resolved();
      var d = n.requirements();
      var ctx = step.pin().context();
      var role = i == 0 ? Role.SOURCE : Role.OPERATOR;
      proofs.put(step.id(), step.proof());
      nodes.add(new NodeSpec(n, step.pin().catalogGeneration(), step.proof().response().basis().validationAttempt(), role,
          i == 0 ? new Connector(id("scenario"), digest("input")) : null,
          PlanningFingerprint.of("node-resource-context-v1", ctx), ctx.resources()));
      var in = new ArrayList<PortMapping>();
      var out = new ArrayList<PortMapping>();
      if (i > 0) {
        var prev = steps.get(i - 1);
        var input = id(step.pin().operatorType().equals(old.type()) ? "inlet" : "in");
        var edge = new EdgeSpec(id("to-" + step.id().value()), new PortRef(prev.id(), id("out")),
            new PortRef(step.id(), input), prev.resolved().outputContracts().get("out"));
        in.add(new PortMapping(input, edge.to(), edge.edgeId()));
        exchanges.add(new ExchangeSpec(edge.edgeId(), edge, prev.id(), step.id(), id("out"), input,
            Mode.FORWARD, d.partition(), d.orderingProfile()));
        links.add(new PartitionPlanner.Exchange(edge.edgeId(), prev.id(), step.id(), null, List.of()));
      }
      if (i + 1 < steps.size())
        out.add(new PortMapping(id("out"), new PortRef(step.id(), id("out")), id("to-" + steps.get(i + 1).id().value())));
      stages.add(new StageSpec(step.id(), List.of(step.id()), role, d, in, out, List.of()));
      progress.put(step.id(), RuntimeWindow.ProgressSource.VERIFIED_MARKER);
      placement.add(new PartitionPlanner.Stage(step.id(), d.partition(), d.orderingProfile(),
          n.requiredCapabilities().stream().map(Identity::new).toList(),
          List.of(new PartitionPlanner.Budget(32768, 128, caps.stream().map(Identity::new).toList())),
          null, members.stream().map(m -> new PartitionPlanner.Member(id(m), 16384, 64, null)).toList()));
    }
    var last = steps.get(steps.size() - 1);
    var terminal = new TerminalSpec(new PortRef(last.id(), id(last.pin().operatorType().equals(old.type()) ? "row" : "out")),
        TerminalMode.DISCARD_AUDITED);
    var fingerprint = PlanningFingerprint.of("scenario-graph-v1", steps.stream().map(Step::pin).toList());
    var plan = new ExecutionPlan(id("scenario"), fingerprint, fingerprint, fingerprint, nodes, stages, exchanges, List.of(terminal));
    var request = new PartitionPlanner.Request(fingerprint, null, 1, 1, placement, links);
    var target = new Target(caps, Set.of(
        new Format(StateDescriptor.Kind.VALUE, id("public-value-json"), new Revision("1")),
        new Format(StateDescriptor.Kind.MAP, id("public-value-json"), new Revision("1"))),
        Set.of(id("default")), progress, Set.of(), true);
    return OperatorPlanAdmission.compile(plan, proofs, target, frozen, request, PartitionPlanner.Strategy.STABLE);
  }

  String config(String sample, String mode) throws IOException {
    return "{\"mode\":\"" + mode + "\"," + Files.readString(samples.resolve(sample + ".json")).substring(1);
  }

  void run() throws Exception {
    var inlet = resolve("inlet", ports, "{\"mode\":\"legacy\"}", Map.of(), null);
    var periodic = resolve("periodic", old, """
        {"roles":[{"id":"inlet","unit":"MPa","node":"inlet","port":"out","kind":"INPUT",
        "field":"inlet","point":"inlet","ageMs":15000}],"trigger":"periodic","periodMs":5000}
        """, Map.of(), inlet);
    var legacy = compile(List.of(inlet, periodic), List.of("A"), true, assets);
    require(!ManagedProfile.requested(periodic.resolved()) && legacy.details().get(1).timers() == 1, "legacy timer");
    System.out.println("PASS legacy plan " + legacy.fingerprint().value());

    var counter = resolve("counter", ports, "{\"mode\":\"counter\"}", Map.of(), null);
    var changes = resolve("delta", delta, "{\"spaceId\":\"" + space.value() + "\"}", counterResources, counter);
    var shift = resolve("shift", ports, config("shift", "shift"), shiftResources, changes);
    var steps = List.of(counter, changes, shift);
    var members = List.of("M11", "M12");
    var approved = compile(steps, members, true, assets);
    require(approved.details().get(1).stateBytes() == 16384 && approved.details().get(2).stateBytes() == 1024,
        "state reservation");
    var preview = approved.preview(new WorkbenchMessages.GraphRef(space.value(), "energy", "1"), "preview", 1,
        shift.id(), "snapshot");
    var codec = new WorkbenchJsonCodec();
    require(preview.equals(codec.read(codec.write(new WorkbenchJsonCodec.Message("plan", preview))).data()), "preview");
    require(preview.explanation().contains("2 块表互斥汇总"), "scope");
    System.out.println("PASS shift plan " + approved.fingerprint().value() + " " + preview.explanation());
    reject("MANAGED_COMBINATION_MISSING", "/nodes/delta/requiredCapabilities", () -> compile(steps, members, false, assets));
    reject("METER_KEY_OUT_OF_SCOPE", "/stages/delta/members/M15", () -> compile(steps, List.of("M15"), true, assets));
    var wrong = new Assets(assets.access(), Map.of(scope, assets.documents().get(scope).replace("M11", "M91"),
        calendar, assets.documents().get(calendar)), Map.of());
    reject("RESOURCE_DIGEST_MISMATCH", "/nodes/delta/config/scopeId", () -> compile(steps, members, true, wrong));
    var missing = new Assets(assets.access(), Map.of(calendar, assets.documents().get(calendar)), Map.of());
    reject("METERING_VERSION_MISSING", "/nodes/delta/config/scopeVersion", () -> compile(steps, members, true, missing));
    var denied = new Assets(new AssetResourceRef.ReadScope(space, Set.of(calendar)), assets.documents(), Map.of());
    reject("SCOPE_DENIED", "/nodes/delta/config/scopeVersion", () -> compile(steps, members, true, denied));
    var next = new Assets(assets.access(), Map.of(scope, assets.documents().get(scope),
        calendar, Files.readString(Path.of("calendar-v4.json"))), Map.of());
    reject("RESOURCE_DIGEST_MISMATCH", "/nodes/shift/config/window/calendar/resourceId",
        () -> compile(steps, members, true, next));
    var overlap = resolve("overlap", ports, config("overlap", "shift"), shiftResources, changes);
    reject("INCLUDED_METER", "/nodes/overlap/config/metering/selected/0",
        () -> compile(List.of(counter, changes, overlap), List.of("M01", "M11"), true, assets));
    var shifted = resolve("join", ports, config("shifted", "join"), Map.of(), shift);
    reject("WINDOW_START_MISMATCH", "/nodes/join/config/window/startMillis",
        () -> compile(List.of(counter, changes, shift, shifted), members, true, assets));
    require(reads == 15 && expectedReads.size() == reads, "7 nodes, two phases and one stale discovery expected");
    Files.write(Path.of("reads.tsv"), expectedReads, StandardCharsets.UTF_8);
  }

  public static void main(String[] args) throws Exception { new AdmissionProbe(args).run(); }
}
