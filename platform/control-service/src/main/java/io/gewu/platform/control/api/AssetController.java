package io.gewu.platform.control.api;

import static io.gewu.platform.control.client.ControlJson.text;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.asset.AssetGraph.*;
import io.gewu.platform.asset.AssetModel.*;
import io.gewu.platform.asset.AssetPairing;
import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.asset.PointProduction;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.AssetBindingSnapshot;
import io.gewu.platform.contracts.MultiRoleSnapshot;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

/** 对外只开放资产编辑和授权快照查询。运行的持有与释放由宿主使用可信身份调用。 */
@RestController
@RequestMapping("/api/control/spaces/{space}/assets")
@ConditionalOnProperty(name = "gewu.assets.enabled", havingValue = "true")
public final class AssetController extends CatalogController {
  private final String configuredSpace;
  private final HttpRunPreparationAuthority authority;
  private final AssetManagement assets;
  private final AssetBindingSnapshotJsonCodec codec = new AssetBindingSnapshotJsonCodec();

  private long expiryWarningMillis;

  @Value("${gewu.assets.metering-expiry-warning}")
  void expiryWarning(String value) {
    var warning = Duration.parse(value);
    if (warning.isNegative()) throw new IllegalArgumentException("INVALID_METERING_WARNING");
    expiryWarningMillis = warning.toMillis();
  }

  public AssetController(@Value("${gewu.assets.space-id}") String configuredSpace,
                         HttpRunPreparationAuthority authority, AssetManagement assets) {
    this.configuredSpace = new Identity(configuredSpace).value();
    this.authority = authority;
    this.assets = assets;
  }

  private Access access(HttpServletRequest request, String space, boolean write) {
    String token = bearer(request);
    if (!configuredSpace.equals(space)) throw new SecurityException();
    var access = authority.authorizeAssets(token, space);
    if (!configuredSpace.equals(access.space().value())) throw new SecurityException();
    access.check(write);
    return access;
  }

  @GetMapping
  public ResponseEntity<?> directory(@PathVariable String space, HttpServletRequest request) {
    return reply(200, assets.directory(access(request, space, false)));
  }

  private static final String METERING = "/metering/{kind}/{id}";

  @GetMapping(METERING)
  public ResponseEntity<?> metering(@PathVariable String space, @PathVariable String kind,
      @PathVariable String id, HttpServletRequest request) {
    return MeteringHttp.respond(() -> {
      var access = access(request, space, false);
      long now = System.currentTimeMillis();
      return assets.metering().index(access, MeteringHttp.target(kind, id),
          now, Math.addExact(now, expiryWarningMillis));
    });
  }

  @GetMapping(METERING + "/{resourceKind}/{resourceId}/{version}")
  public ResponseEntity<?> resource(@PathVariable String space, @PathVariable String kind,
      @PathVariable String id, @PathVariable String resourceKind, @PathVariable String resourceId,
      @PathVariable String version, HttpServletRequest request) {
    return MeteringHttp.respond(() -> {
      var access = access(request, space, false);
      var ref = MeteringHttp.ref(space, resourceKind, resourceId, version);
      return json(assets.metering().read(access, MeteringHttp.target(kind, id), ref));
    });
  }

  @PostMapping(value = METERING + "/publish", consumes = "application/json")
  public ResponseEntity<?> publishResource(@PathVariable String space, @PathVariable String kind,
      @PathVariable String id, HttpServletRequest request) {
    return MeteringHttp.respond(() -> {
      var access = access(request, space, true);
      var input = body(request, "name", "resource");
      var resource = input.get("resource");
      var ref = MeteringHttp.ref(resource.get("ref"));
      var revision = assets.metering().publish(access, MeteringHttp.target(kind, id), ref,
          text(input, "name"), ControlJson.write(resource));
      return Map.of("directoryRevision", revision);
    });
  }

  @PostMapping(value = METERING + "/default", consumes = "application/json")
  public ResponseEntity<?> defaultCalendar(@PathVariable String space, @PathVariable String kind,
      @PathVariable String id, HttpServletRequest request) {
    return MeteringHttp.respond(() -> {
      var access = access(request, space, true);
      var input = readBody(request);
      var calendar = MeteringHttp.calendar(input);
      var revision = assets.metering().setDefault(access, MeteringHttp.target(kind, id),
          text(input, "expectedRevision"), calendar);
      return Map.of("directoryRevision", revision);
    });
  }

  /** 候选来自画布，只做只读核验。发布宿主须用自己的冻结计划在目录锁内重新裁决。 */
  @PostMapping(value = "/point-preflight", consumes = "application/json")
  public ResponseEntity<?> preflightPoints(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var input = body(request, "graphId", "graphRevision", "directoryRevision", "writes");
    var plan = ControlJson.read(ControlJson.write(input).getBytes(java.nio.charset.StandardCharsets.UTF_8),
        PointProduction.Plan.class);
    var previous = request.getParameter("previousRequest");
    if (previous == null) return reply(200, assets.production().preview(access, plan));

    // 换版必须指明原已绑定请求。只读预检不改变写权，旧版与待决版都参与防环。
    return reply(200, assets.production().previewChange(access, new PointProduction.Change(plan, previous, null)));
  }

  @GetMapping("/instances/{asset}/points/{point}/dependencies")
  public ResponseEntity<?> dependencies(@PathVariable String space, @PathVariable String asset,
                                         @PathVariable String point, HttpServletRequest request) {
    var access = access(request, space, false);
    return reply(200, assets.production().detail(access, new PointProduction.Key(asset, point)));
  }

  @PostMapping(value = "/templates", consumes = "application/json")
  public ResponseEntity<?> template(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "name", "points");
    return reply(200, assets.template(access, text(body, "id"), text(body, "expectedRevision"),
        text(body, "name"), specs(body)));
  }

  private static List<Spec> specs(JsonNode body) {
    var points = new ArrayList<Spec>();
    for (var p : array(body, "points")) {
      shape(p, "templatePointId", "name", "pointCode", "type", "unit");
      points.add(new Spec(text(p, "templatePointId"), text(p, "name"), text(p, "pointCode"),
          text(p, "type"), text(p, "unit")));
    }

    return points;
  }

  @PostMapping(value = "/assets", consumes = "application/json")
  public ResponseEntity<?> instance(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "name", "templateId", "templateRevision", "points");
    return reply(200, assets.asset(access, text(body, "id"), text(body, "expectedRevision"),
        text(body, "name"), text(body, "templateId"), text(body, "templateRevision"), inherited(body)));
  }

  private static List<Inherited> inherited(JsonNode body) {
    var points = new ArrayList<Inherited>();
    for (var p : array(body, "points")) {
      shape(p, "templatePointId", "businessPointId");
      points.add(new Inherited(text(p, "templatePointId"), text(p, "businessPointId")));
    }

    return points;
  }

  @PostMapping(value = "/releases", consumes = "application/json")
  public ResponseEntity<?> publish(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "points", "attributes", "allowExtensions");
    var attributes = new ArrayList<Attribute>();
    for (var item : array(body, "attributes")) {
      shape(item, "id", "type", "unit");
      attributes.add(new Attribute(text(item, "id"), text(item, "type"), text(item, "unit")));
    }
    return reply(200, assets.publish(access, new ReleaseRequest(text(body, "id"),
        text(body, "expectedRevision"), specs(body), attributes, flag(body, "allowExtensions"))));
  }

  @PostMapping(value = "/upgrades/{operation}", consumes = "application/json")
  public ResponseEntity<?> upgrade(@PathVariable String space, @PathVariable String operation,
                                   HttpServletRequest request) throws IOException {
    boolean apply = apply(operation);
    var access = access(request, space, apply);
    var body = body(request, "id", "expectedRevision", "templateRevision", "points");
    return reply(200, assets.upgrade(access, new Upgrade(text(body, "id"), text(body, "expectedRevision"),
        text(body, "templateRevision"), inherited(body)), apply));
  }

  @PostMapping(value = "/attributes", consumes = "application/json")
  public ResponseEntity<?> confirm(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "attributes");
    return reply(200, assets.confirm(access, text(body, "id"), text(body, "expectedRevision"),
        strings(body.get("attributes"))));
  }

  @GetMapping("/groups/{group}/graph")
  public ResponseEntity<?> graph(@PathVariable String space, @PathVariable String group,
                                 HttpServletRequest request) {
    return reply(200, assets.graph(access(request, space, false), group));
  }

  @GetMapping("/instances/{id}/parts")
  public ResponseEntity<?> parts(@PathVariable String space, @PathVariable String id,
                                 HttpServletRequest request) {
    return reply(200, assets.parts(access(request, space, false), id));
  }

  @PostMapping(value = "/relations/{operation}", consumes = "application/json")
  public ResponseEntity<?> relation(@PathVariable String space, @PathVariable String operation,
                                    HttpServletRequest request) throws IOException {
    boolean apply = apply(operation);
    var access = access(request, space, apply);
    var body = body(request, "expectedRevision", "kind", "parent", "role", "target", "active");
    var edge = new Edge(Relation.valueOf(text(body, "kind")), text(body, "parent"),
        text(body, "role"), text(body, "target"));
    return reply(200, assets.relation(access, text(body, "expectedRevision"), edge,
        flag(body, "active"), apply));
  }

  @PostMapping(value = "/bindings/preflight", consumes = "application/json")
  public ResponseEntity<?> preflight(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, false);
    var body = body(request, "rows");
    var rows = new ArrayList<AssetPairing.Row>();
    for (var row : array(body, "rows")) {
      shape(row, "spaceId", "sourceInstanceId", "streamId", "streamRevision", "parserRevision",
          "deviceId", "pointCode", "acquisitionPointId", "assetId", "businessPointId", "assetRevision");
      var origin = new Origin(text(row, "spaceId"), text(row, "streamId"), text(row, "streamRevision"),
          text(row, "parserRevision"), text(row, "sourceInstanceId"));
      rows.add(new AssetPairing.Row(origin, text(row, "deviceId"), text(row, "pointCode"),
          text(row, "acquisitionPointId"), text(row, "assetId"), text(row, "businessPointId"),
          text(row, "assetRevision")));
    }

    return reply(200, assets.preflight(access, rows));
  }

  private static Map<String, String> strings(JsonNode node) {
    if (!node.isObject()) throw invalid();
    var values = new LinkedHashMap<String, String>();
    for (var key : node.propertyNames()) values.put(key, text(node, key));
    return values;
  }

  private static boolean flag(JsonNode body, String key) {
    if (!body.get(key).isBoolean()) throw invalid();
    return body.get(key).booleanValue();
  }

  private static boolean apply(String operation) {
    return switch (operation) {
      case "preview" -> false;
      case "apply" -> true;
      default -> throw invalid();
    };
  }

  @PostMapping(value = "/extensions", consumes = "application/json")
  public ResponseEntity<?> extend(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "point");
    var p = body.get("point");
    shape(p, "businessPointId", "name", "pointCode", "type", "unit");
    var point = new Extension(text(p, "businessPointId"), text(p, "name"), text(p, "pointCode"),
        text(p, "type"), text(p, "unit"));

    return reply(200, assets.extend(access, text(body, "id"), text(body, "expectedRevision"), point));
  }

  @PostMapping(value = "/groups", consumes = "application/json")
  public ResponseEntity<?> group(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "members");
    var members = new ArrayList<String>();
    for (var member : array(body, "members")) {
      if (!member.isTextual()) throw invalid();
      members.add(member.stringValue());
    }

    return reply(200, assets.members(access, text(body, "id"), text(body, "expectedRevision"), members));
  }

  @PostMapping(value = "/bindings", consumes = "application/json")
  public ResponseEntity<?> bind(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "businessPointId", "stream",
        "acquisitionPointId", "deviceId", "fieldPath");
    var ref = body.get("stream");
    shape(ref, "spaceId", "sourceInstanceId", "streamId", "streamRevision", "parserRevision");
    var origin = new Origin(text(ref, "spaceId"), text(ref, "streamId"), text(ref, "streamRevision"),
        text(ref, "parserRevision"), text(ref, "sourceInstanceId"));

    return reply(200, assets.bind(access, text(body, "id"), text(body, "expectedRevision"),
        text(body, "businessPointId"), origin, text(body, "acquisitionPointId"),
        text(body, "deviceId"), text(body, "fieldPath")));
  }

  @PostMapping(value = "/model-snapshots", consumes = "application/json")
  public ResponseEntity<?> freezeModel(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "revision", "memberRole", "roles");
    return reply(200, assets.freezeModel(access, text(body, "id"), text(body, "expectedRevision"),
        text(body, "revision"), text(body, "memberRole"), strings(body.get("roles"))));
  }

  @GetMapping("/groups/{group}/model-snapshot")
  public ResponseEntity<?> modelSnapshot(@PathVariable String space, @PathVariable String group,
      @RequestParam String revision, @RequestParam String contentDigest, HttpServletRequest request) {
    var access = access(request, space, false);
    var ref = new Reference(space, group, revision, contentDigest).contract();
    return reply(200, json(codec.writeRoles(assets.readModel(access, ref))));
  }

  @PostMapping(value = "/model-differences", consumes = "application/json")
  public ResponseEntity<?> modelDifferences(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, false);
    var body = body(request, "before", "after");
    return reply(200, assets.compareModels(access, reference(body.get("before")), reference(body.get("after"))));
  }

  @PostMapping(value = "/snapshots", consumes = "application/json")
  public ResponseEntity<?> freeze(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, true);
    var body = body(request, "id", "expectedRevision", "templatePointId", "revision");

    return reply(200, assets.freeze(access, text(body, "id"), text(body, "expectedRevision"),
        text(body, "templatePointId"), text(body, "revision")));
  }

  @GetMapping("/groups/{group}/snapshot")
  public ResponseEntity<?> snapshot(@PathVariable String space, @PathVariable String group,
      @RequestParam String revision, @RequestParam String contentDigest, HttpServletRequest request) {
    var access = access(request, space, false);
    var ref = new Reference(space, group, revision, contentDigest).contract();
    var snapshot = assets.readAny(access, ref);
    return reply(200, json(snapshot instanceof MultiRoleSnapshot roles
        ? codec.writeRoles(roles) : codec.write((AssetBindingSnapshot) snapshot)));
  }

  @GetMapping("/groups/{group}/comparison")
  public ResponseEntity<?> compare(@PathVariable String space, @PathVariable String group,
      @RequestParam String revision, @RequestParam String contentDigest, @RequestParam String groupRevision,
      HttpServletRequest request) {
    var access = access(request, space, false);
    var ref = new Reference(space, group, revision, contentDigest).contract();
    var result = assets.compare(access, ref, groupRevision);
    var diff = result.difference();

    return reply(200, Map.of("before", json(codec.write(result.before())), "groupRevision", groupRevision,
        "members", diff.members(), "added", diff.added(), "removed", diff.removed(),
        "missing", diff.missing(), "bindingChanges", diff.bindingChanges()));
  }

  @PostMapping(value = "/differences", consumes = "application/json")
  public ResponseEntity<?> difference(@PathVariable String space, HttpServletRequest request) throws IOException {
    var access = access(request, space, false);
    var body = body(request, "before", "after");
    return reply(200, assets.compare(access, reference(body.get("before")), reference(body.get("after"))));
  }

  private static SnapshotRef reference(JsonNode ref) {
    shape(ref, "spaceId", "groupId", "revision", "contentDigest");
    return new Reference(text(ref, "spaceId"), text(ref, "groupId"), text(ref, "revision"),
        text(ref, "contentDigest")).contract();
  }

  private static JsonNode array(JsonNode body, String field) {
    var array = body.get(field);
    if (!array.isArray()) throw invalid();
    return array;
  }
}
