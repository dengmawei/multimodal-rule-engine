package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static io.gewu.platform.control.domain.TransferChecks.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.ManagedRunLifecycle.Evidence;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.OperatorPlanAdmission.*;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.sdk.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;

/** 固定授权样本。真实编译并冻结键集，包服务回执、Worker 的冻结与回读由受控夹具提供。 */
class ManagedRunSample implements ManagedRunLifecycle.AuthoritySource {
  static Identity id(String text) { return new Identity(text); }
  static PackageDigest digest(String text) { return PackageDigest.ofBytes(text.getBytes(UTF_8)); }
  static final Scope scope = new Scope(id("plant"), id("pump"), id("run1"));
  static final Identity actor = id("operator"), node = id("meter"), stage = id("report");
  static final PackageDigest sdk = digest("sdk"), zip = digest("report.zip");
  static final IdentityProof first = new IdentityProof("worker1", "session1", sdk.value());
  static final IdentityProof second = new IdentityProof("worker2", "session2", sdk.value());
  static final CodecRef codec = new CodecRef(zip,
      new Manifest.Codec("state", "PUBLIC_VALUE_CODEC_V1", "sample.Report", "1", new PackagePath("value.json")),
      digest("schema"));
  static final long boundary = 1768694400000L;
  static final Slot p0 = new Slot(stage, id("p0"));
  final Map<Integer, Compiled> plans = new HashMap<>();
  List<Branch> branches;
  boolean alarm, window, delivery, unknown, denied;
  int slots = 4;

  ManagedRunSample() throws Exception {
    var document = Files.readString(Path.of("../contract-json/src/test/resources/metering-calendar/v1/calendar-v3.json"))
        .replace("\r\n", "\n");
    var version = new Revision("1");
    var ref = new AssetResourceRef(scope.space(), AssetResourceRef.Kind.PRODUCTION_CALENDAR,
        id("line"), new Revision("3"));
    var access = new AssetResourceRef.ReadScope(scope.space(), Set.of(ref));
    var calendar = new MeteringResourceJsonCodec().readCalendar(document, ref, access);
    branches = List.of(new Branch(node, digest(document), calendar, Set.of(View.SHIFT, View.PRODUCTION_DAY)));
    var resources = Map.of(ref.resourceId(), new ResourceSnapshot(ref.resourceId(), ResourceSnapshot.Kind.CALENDAR,
        digest(document), new PublicValue.ObjectValue(Map.of()), Set.of("readCalendar")));
    var context = new PackagePlanningWire.Context(version, resources);
    var pin = new PackagePlanningWire.Node(scope.space(), node, zip, "test.report", version, "{}", context);
    var basis = new PackagePlanningWire.Basis(id("install"), id("attempt"), digest("inventory"));
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var ports = new PortShape(List.of());
    var definition = new PackagePlanningWire.Definition(config.json(), config.fingerprint(), ports);
    var discovery = PackagePlanningWire.discoveryDigest(pin, basis, definition);
    var json = PackagePlanningWire.write(new PackagePlanningWire.Request(id("request"), PlanningWire.Phase.RESOLVE,
        pin, discovery, new InputContracts(Map.of())));
    var key = new EventContract.KeySemantics("pump", List.of("entityKey"), id("text"));
    var demands = new NodeRequirements(new NodeRequirements.Partition(id("pump"), key),
        new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME, id("event-ms"), false, false), id("ordered"),
        NodeRequirements.AsyncMode.NONE, Set.of(EventContract.ChangeMode.APPEND), id("append"), id("default"));
    var descriptor = new StateDescriptor(node, "reading", StateDescriptor.Kind.VALUE, key,
        ValueType.Primitive.INT64, null, null, id("public-value-json"), version,
        StateDescriptor.CleanupPolicy.retained(), new StateDescriptor.ResourceLimit(64, 1));
    var capabilities = Set.of("KEYED_STATE_V1");
    var resolved = new ResolvedNode(node, pin.operatorType(), zip, new ConfigView(config.value()),
        config.fingerprint(), ports, Map.of(), List.of(descriptor), demands, Map.of(ref.resourceId(), digest(document)),
        capabilities, List.of());
    var response = new PackagePlanningWire.Response(PlanningWire.digest(json), PlanningWire.Phase.RESOLVE, "OK",
        basis, discovery, null, resolved, List.of());
    var proof = new Proof(definition, json, response);
    var spec = new ExecutionPlan.NodeSpec(resolved, version, basis.validationAttempt(), ExecutionPlan.Role.OPERATOR,
        null, PlanningFingerprint.of("node-resource-context-v1", context), resources);
    var graph = new ExecutionPlan(scope.rules(), digest("graph"), digest("input"), digest("plan"), List.of(spec),
        List.of(new ExecutionPlan.StageSpec(stage, List.of(node), ExecutionPlan.Role.OPERATOR, demands,
            List.of(), List.of(), List.of())), List.of(), List.of());
    var target = new OperatorPlanAdmission.Target(capabilities,
        Set.of(new Format(descriptor.kind(), descriptor.codecId(), version)),
        Set.of(id("default")), Map.of(), Set.of(), true);
    var assets = new Assets(access, Map.of(ref, document), Map.of());
    var required = capabilities.stream().map(Identity::new).toList();
    var members = IntStream.range(0, 16)
        .mapToObj(i -> new PartitionPlanner.Member(id("G" + i), 64, 2, null)).toList();
    for (int count : List.of(1, 2)) {
      var layout = new PartitionPlanner.Stage(stage, demands.partition(), demands.orderingProfile(), required,
          Collections.nCopies(count, new PartitionPlanner.Budget(1024, 32, required)), null, members);
      var request = new PartitionPlanner.Request(graph.planFingerprint(), PartitionPlanner.Preference.BALANCED,
          1, 1, List.of(layout), List.of());
      plans.put(count, OperatorPlanAdmission.compile(graph, Map.of(node, proof), target, assets, request,
          PartitionPlanner.Strategy.STABLE));
    }
  }

  Command cmd(String name, long revision, Operation action, String version, int partitions) {
    if (action == REVOKE)
      return new Command(scope, id(name), revision, action, null, null, null, null, null, false);
    return new Command(scope, id(name), revision, action, id(version), plans.get(partitions).fingerprint(),
        action == MOVE ? second : first, action == MOVE ? p0 : null,
        action == SWITCH || action == ROLLBACK ? boundary : null, true);
  }

  private Image image(Slice slice, Identity version, long epoch, boolean active) {
    var partition = slice.slot().at(scope, version);
    var head = new Boundary(partition, epoch, epoch, digest(version.value() + slice.slot() + epoch));
    var cells = slice.keys().stream().map(k -> new Cell(k, digest(k.value().value()))).toList();
    var actions = slice.keys().stream().filter(k -> active && k.value().equals(id("G1")))
        .map(k -> new Action(node, k, id("timer"), RuntimeWindow.Domain.EVENT_TIME, boundary + 10, 7)).toList();
    return new Image(head, Map.of("in", active ? 10L : 0L), codec, digest("proof" + head),
        digest("inbox"), digest("attempt1"), cells, actions, alarm ? Set.of(id("A1")) : Set.of(),
        window ? Set.of(id("W1")) : Set.of(), delivery, false);
  }

  static Authority authority(Grant grant, Image image) {
    return new Authority(image.head(), grant.epoch(), grant.permit(), Map.of(id("in"), image.positions().get("in")),
        image.format(), null);
  }

  public void authorize(Identity who, Command cmd) {
    if (!actor.equals(who) || !cmd.scope().equals(scope)) throw new SecurityException("DENIED");
  }

  public Evidence evidence(Command cmd, State state) {
    var compiled = plans.values().stream().filter(p -> p.fingerprint().equals(cmd.fingerprint()))
        .findFirst().orElseThrow();
    var plan = Plan.freeze(scope, cmd.version(), compiled, sdk, codec, branches);
    var reservation = new Reservation(cmd.target(), cmd.fingerprint(), plan.packages(), slots, 1024, 32, 4096);
    var cuts = new HashMap<Slot, Cut>();
    var restored = new HashMap<Slot, Image>();
    for (var grant : state.grants()) {
      if (cmd.operation() == MOVE && !cmd.move().equals(grant.slot())) continue;
      var slice = state.plan().slices().stream().filter(s -> s.slot().equals(grant.slot())).findFirst().orElseThrow();
      var image = image(slice, state.plan().version(), grant.epoch(), true);
      var authority = authority(grant, image);
      if (unknown) authority = new Authority(image.head(), grant.epoch(), grant.permit(),
          authority.nextPositions(), codec, image.head());
      cuts.put(grant.slot(), new Cut(grant.worker(), authority, image, cmd.switchMillis()));
    }
    if (cmd.operation() == MOVE) restored.put(cmd.move(), cuts.get(cmd.move()).image());
    else for (var slice : plan.slices())
      restored.put(slice.slot(), image(slice, cmd.version(), 0, cmd.operation() != START));
    return new Evidence(compiled, sdk, codec, branches, reservation, cuts, restored, 2048);
  }

  public void verify(Command cmd, Evidence proof) { require(!denied, "AUTHORIZATION_CHANGED"); }
  public void access(IdentityProof worker, Partition partition) { require(!denied, "ACCESS_DENIED"); }
}
