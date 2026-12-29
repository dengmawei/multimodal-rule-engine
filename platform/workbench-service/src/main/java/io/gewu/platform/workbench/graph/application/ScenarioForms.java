package io.gewu.platform.workbench.graph.application;

import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 内置表单提供算子参数与接线，实例仍只保存原图五字段。模板来自同空间、指定修订的草稿。 */
public final class ScenarioForms {
  private ScenarioForms() {}

  public enum Kind {
    PRESSURE, REALTIME, WINDOW, ALARM, METER, POWER;

    Map<String, String> units() {
      return switch (this) {
        case PRESSURE -> Map.of("inlet", "MPa", "outlet", "MPa");
        case METER -> Map.of("reading", "kWh");
        case POWER -> Map.of("power", "kW");
        case REALTIME -> Map.of("temp", "℃");
        default -> Map.of("temperature", "℃");
      };
    }
  }

  public record Selection(Kind kind, String groupId, Map<String, String> roles, String scopeId,
                          String scopeVersion, String snapshotDigest) {
    public Selection {
      new Identity(groupId);
      roles = Map.copyOf(roles);
      if (kind == null || !roles.keySet().equals(kind.units().keySet())
          || new HashSet<>(roles.values()).size() != roles.size()) throw new IllegalArgumentException();
      roles.values().forEach(Identity::new);
      if (kind == Kind.METER) {
        new Identity(scopeId);
        new Revision(scopeVersion);
      } else if (scopeId != null || scopeVersion != null) throw new IllegalArgumentException();
      if (snapshotDigest != null) new PackageDigest(snapshotDigest);
    }
  }

  public record Scope(Selection selection, String groupRevision, String bindingDigest, Resource calendar,
                      long editSequence, List<Target> targets) {
    public Scope {
      Objects.requireNonNull(selection);
      new Revision(groupRevision);
      new PackageDigest(bindingDigest);
      targets = List.copyOf(targets);
      if (targets.size() > 32 || editSequence < 0) throw new IllegalArgumentException();
    }
  }
  public record Target(String id, String bindingRevision) {
    public Target {
      new Identity(id);
      new Revision(bindingRevision);
    }
  }
  public record Edit(String saveId, String expectedRevision, String title, String graphJson, String editorStateJson) {}
  public record Form(Edit edit, List<GraphWorkbenchService.Issue> diagnostics) {}
  private static final JsonNode PATTERNS = patterns();

  private static JsonNode patterns() {
    try (var input = ScenarioForms.class.getResourceAsStream("/graph/scenario-forms.json")) {
      return read(new String(input.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException invalid) {
      throw new IllegalStateException("SCENARIO_FORMS_UNAVAILABLE", invalid);
    }
  }

  static JsonNode pattern(Kind kind) { return PATTERNS.get(kind.name()); }

  public static Map<Kind, Object> catalog() {
    var result = new EnumMap<Kind, Object>(Kind.class);
    for (var kind : Kind.values()) result.put(kind, Map.of("roles", kind.units(), "nodes", pattern(kind)));
    return result;
  }

  static Scope scope(String editor) {
    var scope = read(editor).get("scenarioPlan");
    if (scope == null) return null;
    if (!scope.path("editSequence").isNumber()) throw new GraphException("SCENARIO_SEQUENCE_INVALID", 400);
    try {
      scope.get("editSequence").decimalValue().longValueExact();
    } catch (ArithmeticException invalid) {
      throw new GraphException("SCENARIO_SEQUENCE_INVALID", 400);
    }
    return decode(scope.toString(), Scope.class);
  }

  static List<Edge> edges(Kind kind) {
    var result = new ArrayList<Edge>();
    for (var node : pattern(kind)) {
      for (var input : node.path("inputs")) {
        var to = new Endpoint(string(node, "nodeId"), string(input, "input"));
        result.add(new Edge(to.nodeId() + "." + to.portId(),
            decode(input.get("from").toString(), Endpoint.class), to));
      }
    }
    return result;
  }

  /** 换组只继承原算子参数。丢弃成员、日历、布局、结果目标和原引用，按新范围重建。 */
  static final Edge ALARM_EDGE = new Edge("condition.in", new Endpoint("source", "out"), new Endpoint("condition", "in"));
  static final Edge METER_EDGE = new Edge("delta.in", new Endpoint("source", "out"), new Endpoint("delta", "in"));

  static Edge sourceEdge(Kind kind) {
    return switch (kind) {
      case METER -> METER_EDGE;
      case POWER -> new Edge("integral.in", new Endpoint("source", "out"), new Endpoint("integral", "in"));
      case ALARM -> ALARM_EDGE;
      case WINDOW -> SOURCE_EDGE;
      default -> throw new IllegalArgumentException("UNSUPPORTED_SOURCE");
    };
  }

  static List<String> terminalNodes(Kind kind) {
    if (kind == Kind.POWER) return List.of("integral");
    return kind == Kind.METER ? List.of("shift", "day") : List.of(kind == Kind.ALARM ? "count" : "equal");
  }

  static final Edge SOURCE_EDGE = new Edge("window.in", new Endpoint("source", "out"), new Endpoint("window", "in"));

  static Form build(String space, JsonNode request, PreparedGraphSnapshot template, ScenarioAssets assets,
                    ScenarioWindowSource.Approval source, io.gewu.platform.plan.ExecutionPlan.HttpReceipt target) {
    var selection = assets.selection();
    var kind = selection.kind();
    var configs = new TreeMap<String, JsonNode>();
    if (template != null) {
      var original = scope(template.editorStateJson());
      if (original == null || original.selection().kind() != kind)
        throw new GraphException("SCENARIO_TEMPLATE_MISMATCH", 422);
      var codec = new ConfigurationJsonCodec();
      for (var node : read(template.graphJson()).path("nodes"))
        configs.put(string(node, "nodeId"), codec.schemaTree(codec.canonicalize(string(node, "configJson"))));
    }

    var nodes = new ArrayList<Object>();
    for (var row : pattern(kind)) {
      var type = string(row, "operatorType");
      var id = string(row, "nodeId");
      var pin = request.path("packages").path(type);
      exact(pin, "packageDigest", "catalogGeneration");
      var config = (ObjectNode) configs.getOrDefault(id, row.get("config")).deepCopy();
      if (type.equals("asset.input")) config.put("snapshot", selection.groupId());
      if (kind == Kind.METER) {
        config.put("spaceId", space).put("scopeId", selection.scopeId()).put("scopeVersion", selection.scopeVersion());
        if (!id.equals("delta")) {
          if (assets.calendar() == null) return new Form(null, assets.issues());
          config.put("calendarId", assets.calendar().resourceId())
              .put("calendarVersion", assets.calendar().publishedVersion());
        }
      }
      nodes.add(Map.of("nodeId", id, "operatorType", type, "packageDigest", string(pin, "packageDigest"),
          "catalogGeneration", string(pin, "catalogGeneration"), "configJson", write(config)));
    }
    var links = edges(kind);
    var terminals = new ArrayList<Map<String, String>>();
    if (source != null) {
      var binding = source.binding();
      nodes.add(Map.of("nodeId", "source", "operatorType", binding.operatorType(), "packageDigest", binding.digest(),
          "catalogGeneration", Long.toString(binding.generation()), "configJson", source.configJson()));
      links.add(sourceEdge(kind));
      if (kind == Kind.POWER && target != null) {
        terminals.add(Map.of("nodeId", "integral", "portId", "out", "mode", "HTTP_RECEIPT",
            "targetId", target.targetId().value(), "bindingRevision", target.bindingRevision().value(),
            "resourceDigest", target.resourceDigest().value()));
      } else for (var name : terminalNodes(kind))
        terminals.add(Map.of("nodeId", name, "portId", "out", "mode", "DISCARD_AUDITED"));
    }
    var targets = target == null ? List.<Target>of()
        : List.of(new Target(target.targetId().value(), target.bindingRevision().value()));
    var scope = new Scope(selection, assets.groupRevision(), assets.bindingDigest(), assets.calendar(), 0, targets);
    var document = new TreeMap<String, Object>();
    document.put("nodes", nodes);
    document.put("edges", links);
    document.put("terminals", terminals);
    if (kind == Kind.ALARM && target != null) document.put("alarmDelivery", AlarmOutput.document(target));
    var input = input(string(request, "saveId"), string(request, "expectedRevision"), string(request, "title"),
        write(document), write(Map.of("scenarioPlan", scope)));
    return new Form(new Edit(input.saveId(), input.expected().value(), input.title(),
        input.graphJson(), input.editorStateJson()), assets.issues());
  }
}
