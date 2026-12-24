package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.plan.SamplingTrial.*;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Clock;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 试算读权与执行身份分开。只允许已保存的同图修订，绝不写入发布、运行或模板准入记录。 */
public final class SamplingTrials {
  public record Version(String graphRevision, String planFingerprint) {}
  public record Preview(String sourceNodeId, String assetId, String role, String topic,
                        int partition, String position, int limit) {}
  public record SimulatedPoint(String name, String sourceNodeId, String assetId, String role) {}
  public record Expectation(String nodeId, String objectId, String port, String field,
                            int expectedOccurrences, List<Double> expectedValues) {}
  public record Request(Version base, Version candidate, String selectedNodeId, long startMillis, long endMillis,
                        int captureLimit, List<Row> rows, List<SimulatedPoint> simulatedPoints,
                        Preview preview, List<Expectation> expectations) {}
  public record Assertion(Expectation expectation, int observedOccurrences, String status) {}
  public record Coverage(String nodeId, String objectId, long firstMillis, long lastMillis, int observations) {}
  public record Report(Version version, Evidence evidence, boolean complete, List<Coverage> coverage,
                       List<Assertion> assertions, String status) {}
  public record Result(String graphId, String inputMode, Fixture fixture, Preview preview,
                       List<SimulatedPoint> simulatedPoints, Report base, Report candidate, String comparison) {}

  public interface Gateway {
    Evidence execute(Command command);
    JsonNode sample(String bearer, DataStreamContract stream, Preview preview);
  }

  private record Prepared(Version version, ExecutionPlan plan, Map<String, NodeSpec> scope,
                          Map<PackageDigest, MultiRoleSnapshot> snapshots) {}
  private record Input(List<Row> rows, boolean complete) {}

  private final HttpPackageGraphClient permissions;
  private final GraphRunPreparation preparation;
  private final GraphWorkbenchService workbench;
  private final Gateway gateway;
  private final Clock clock;

  public SamplingTrials(HttpPackageGraphClient permissions, GraphRunPreparation preparation,
                        GraphWorkbenchService workbench, Gateway gateway, Clock clock) {
    this.permissions = permissions;
    this.preparation = preparation;
    this.workbench = workbench;
    this.gateway = gateway;
    this.clock = clock;
  }

  public Result run(String bearer, String space, String graph, Request request) {
    var actor = permissions.authorizeDebug(bearer, space, true);
    check(actor, space);
    require(request.base() != null && request.rows() != null && request.simulatedPoints() != null
        && request.simulatedPoints().size() <= 32 && request.expectations() != null
        && request.expectations().size() <= 64, "TRIAL_INPUT_LIMIT");
    var base = prepare(bearer, actor, graph, request.base(), request.selectedNodeId());
    var other = request.candidate();
    if (other != null) {
      require(!Objects.equals(request.base().graphRevision(), other.graphRevision())
          && request.endMillis() > request.startMillis() && request.endMillis() - request.startMillis() <= 15000,
          "TRIAL_COMPARISON_LIMIT");
    }
    var candidate = other == null ? null : prepare(bearer, actor, graph, other, request.selectedNodeId());

    // 两版只取样一次。样本始终取自基线获准快照，第二版须持有完全相同的来源投影。
    check(actor, space);
    var input = request.preview() == null ? manual(request) : sample(bearer, base, request);
    var fixture = new Fixture(request.startMillis(), request.endMillis(), input.rows(), request.captureLimit());
    if (other != null) require(fixture.rows().size() <= 32
        && fixture.endMillis() - fixture.rows().get(0).atMillis() <= 15000, "TRIAL_COMPARISON_LIMIT");
    for (var row : fixture.rows()) {
      var source = base.scope().get(row.sourceNodeId());
      points(space, source, row);
      if (candidate != null) {
        var target = candidate.scope().get(row.sourceNodeId());
        points(space, target, row);
        require(source.resourceSnapshots().equals(target.resourceSnapshots()), "TRIAL_SOURCE_CHANGED");
      }
    }
    for (var point : request.simulatedPoints()) {
      points(space, base.scope().get(point.sourceNodeId()),
          new Row(point.sourceNodeId(), point.assetId(), 0, Map.of(point.role(), 0d)));
    }

    TrialAssertions.validate(base.scope(), request.expectations());
    if (candidate != null) TrialAssertions.validate(candidate.scope(), request.expectations());
    var first = execute(actor, base, request, fixture, input.complete());
    var second = candidate == null ? null : execute(actor, candidate, request, fixture, input.complete());
    check(actor, space);
    var comparison = second == null ? null : TrialAssertions.compare(first, second);
    var mode = request.preview() != null ? "AUTHORIZED_SAMPLE"
        : request.simulatedPoints().isEmpty() ? "MANUAL" : "SIMULATED";
    var result = new Result(graph, mode, fixture, request.preview(), request.simulatedPoints(), first, second, comparison);
    if (write(result).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES)
      throw new GraphException("TRIAL_REPORT_LIMIT", 413);
    return result;
  }

  private Prepared prepare(String bearer, GraphActor actor, String graph, Version version, String selected) {
    var revision = new Revision(version.graphRevision());
    var plan = preparation.forDebug(actor, graph, revision, new PackageDigest(version.planFingerprint())).plan();
    if (!SamplingPlan.uses(plan)) throw new GraphException("TRIAL_PLAN_UNSUPPORTED", 422);
    var resources = workbench.recheckResources(bearer, actor, graph, revision, plan);
    var nodes = new LinkedHashMap<String, NodeSpec>();
    for (var node : scope(plan, selected)) nodes.put(node.resolved().nodeId().value(), node);
    return new Prepared(version, plan, nodes, resources.sampling());
  }

  private void check(GraphActor actor, String space) {
    if (!actor.spaceId().equals(space)) throw new GraphException("TRIAL_SPACE_DENIED", 403);
    if (actor.validUntilMillis() <= clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED", 401);
  }

  private Report execute(GraphActor actor, Prepared prepared, Request request, Fixture fixture, boolean complete) {
    check(actor, actor.spaceId());
    var command = new Command(actor.spaceId(), "trial-" + UUID.randomUUID(),
        ExecutionPlanCodec.freeze(prepared.plan()), request.selectedNodeId(), fixture);
    var evidence = gateway.execute(command);
    return TrialAssertions.evaluate(prepared.version(), command, prepared.scope(), evidence, request.expectations(), complete);
  }

  private Input manual(Request request) {
    var aliases = new HashMap<String, SimulatedPoint>();
    for (var point : request.simulatedPoints()) {
      new Identity(point.name());
      require(aliases.put(point.name(), point) == null, "TRIAL_POINT_DUPLICATE");
    }
    var rows = new ArrayList<Row>();
    for (var row : request.rows()) {
      var values = new TreeMap<String, Double>();
      row.values().forEach((key, value) -> {
        var role = key;
        if (key.startsWith("$")) {
          var point = aliases.get(key.substring(1));
          require(point != null && row.sourceNodeId().equals(point.sourceNodeId())
              && row.assetId().equals(point.assetId()), "TRIAL_POINT_DENIED");
          role = point.role();
        }
        require(values.put(role, value) == null, "TRIAL_POINT_DUPLICATE");
      });
      rows.add(new Row(row.sourceNodeId(), row.assetId(), row.atMillis(), values));
    }
    return new Input(rows, true);
  }

  /** 仅请求该角色的冻结流。控制面负责来源鉴权和只读定位，未入图的字段、原文与设备身份不下发。 */
  private Input sample(String bearer, Prepared base, Request request) {
    var query = request.preview();
    require(request.rows().isEmpty() && request.simulatedPoints().isEmpty()
        && query.limit() >= 1 && query.limit() <= 32 && query.partition() >= 0, "TRIAL_SAMPLE_INVALID");
    long start = Long.parseLong(new Revision(query.position()).value());
    var source = base.scope().get(query.sourceNodeId());
    require(source != null && source.role() == Role.SOURCE, "TRIAL_SOURCE_DENIED");
    var resource = source.resourceSnapshots().values().iterator().next();
    var snapshot = base.snapshots().get(resource.contentDigest());
    if (snapshot == null) throw new GraphException("TRIAL_SOURCE_DENIED", 403);
    points(snapshot.ref().spaceId().value(), source, new Row(query.sourceNodeId(), query.assetId(), 0, Map.of(query.role(), 0d)));
    var binding = snapshot.content().bindings().get(new Identity(query.assetId())).get(new Identity(query.role()));
    var stream = snapshot.content().streams().stream().filter(s -> s.ref().equals(binding.stream())).findFirst().orElseThrow();
    var response = gateway.sample(bearer, stream, query);
    var codec = new DataStreamJsonCodec();
    if (!codec.readStream(response.path("stream").toString()).equals(stream)
        || !response.path("samples").isArray() || response.path("samples").size() > query.limit())
      throw new GraphException("TRIAL_SAMPLE_MISMATCH", 502);

    var rows = new ArrayList<Row>();
    var resolver = snapshot.resolver();
    for (var sample : response.path("samples")) {
      long offset = Math.addExact(start, rows.size());
      if (sample.path("partition").asInt(-1) != query.partition()
          || !Long.toString(offset).equals(string(sample, "position")) || !sample.path("pointer").isNull())
        throw new GraphException("TRIAL_SAMPLE_GAP", 422);
      var values = new TreeMap<String, Double>();
      var readings = codec.parse(stream, query.partition(), offset, string(sample, "rawJson"));
      for (var reading : readings) {
        var resolved = resolver.resolve(reading);
        if (resolved.isEmpty()) continue;
        var target = resolved.get().target();
        if (target.businessPoint().assetId().value().equals(query.assetId())
            && source.resolved().outputContracts().containsKey(target.componentRole().value())) {
          values.put(target.componentRole().value(), ((PublicValue.Float64Value) reading.value()).value());
        }
      }
      if (values.isEmpty()) throw new GraphException("TRIAL_ASSET_DENIED", 403);
      rows.add(new Row(query.sourceNodeId(), query.assetId(), readings.get(0).timestampMillis(), values));
    }
    if (rows.isEmpty()) throw new GraphException("TRIAL_SAMPLE_EMPTY", 422);
    return new Input(rows, rows.size() == query.limit());
  }
}
