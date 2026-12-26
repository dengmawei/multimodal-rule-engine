package io.gewu.platform.json;

import static io.gewu.platform.json.WorkbenchMessages.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import java.util.*;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/** 只编解码工作台投影。既有 HTTP 的严格字段集不能直接接收此信封。 */
public final class WorkbenchJsonCodec {
  // 每个字段都必须出现。仅在明确允许缺值的位置接受显式 null，不把字符串或缺值转换为数字。
  private static final JsonMapper STRICT = JsonSupport.MAPPER.rebuild()
      .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
          DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
      .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
      .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
      .withCoercionConfig(LogicalType.Enum, config -> config
          .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail))
      .withCoercionConfig(LogicalType.Textual, config -> config
          .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
          .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
          .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
      .build();

  private static final Set<String> ENVELOPE = Set.of("formatVersion", "kind", "data");
  private static final Map<String, Class<?>> TYPES = Map.ofEntries(
      Map.entry("draft", Draft.class),
      Map.entry("save", Save.class),
      Map.entry("preview", Preview.class),
      Map.entry("plan", Plan.class),
      Map.entry("trial", Trial.class),
      Map.entry("report", Report.class),
      Map.entry("review", Review.class),
      Map.entry("publish", Publish.class),
      Map.entry("start", Start.class),
      Map.entry("lookup", RequestRef.class),
      Map.entry("receipt", Receipt.class),
      Map.entry("error", Problem.class),
      Map.entry("home", Home.class),
      Map.entry("observation", WorkbenchObservation.class),
      Map.entry("attemptLookup", WorkbenchObservation.AttemptRef.class),
      Map.entry("attemptReceipt", WorkbenchObservation.Target.class));

  public record Message(String kind, Object data) {
    public Message {
      if (data == null || data.getClass() != TYPES.get(kind))
        throw new WireException("/kind", "unsupported workbench message");
    }
  }

  public Message read(String json) {
    var root = JsonSupport.parse(json);
    JsonSupport.fields(root, "", ENVELOPE, ENVELOPE);
    if (JsonSupport.integer(root.get("formatVersion"), "/formatVersion") != 2)
      throw new WireException("/formatVersion", "unsupported workbench version");

    String kind = JsonSupport.string(root.get("kind"), "/kind");
    var type = TYPES.get(kind);
    if (type == null) throw new WireException("/kind", "unsupported workbench message");

    var body = root.get("data");
    try {
      return new Message(kind, STRICT.treeToValue(body, type));
    } catch (RuntimeException invalid) {
      throw new WireException("/data", "invalid workbench message");
    }
  }

  public String write(Message message) {
    return JsonSupport.write(Map.of("formatVersion", 2, "kind", message.kind(), "data", message.data()));
  }

  /** 旧 DraftView 的图和画布保留原文。只支持改标题，不把只读分析或模板来源回传给保存端。 */
  public static final class LegacyDraft {
    private final JsonNode source;
    private final String readOnlyReason;

    private LegacyDraft(JsonNode source) {
      this.source = source;
      new Identity(text("graphId"));
      new Revision(text("revision"));
      text("title");
      var graph = JsonSupport.parse(text("graphJson"));
      var editor = JsonSupport.parse(text("editorStateJson"));
      boolean compatible = Set.of("graphId", "revision", "title", "graphJson", "editorStateJson",
          "analysis", "templateSource").containsAll(source.propertyNames())
          && source.path("analysis").isObject() && editor.isObject()
          && compatibleGraph(graph);
      readOnlyReason = compatible ? null : "旧版保存无法保证保留全部字段，请使用兼容版本打开。";
    }

    // 旧端会重建节点和连线。扩展配置可随原字符串保留，新增结构字段没有对应写入位置。
    private static boolean compatibleGraph(JsonNode graph) {
      if (!graph.path("nodes").isArray() || !graph.path("edges").isArray()
          || graph.has("terminals") && !graph.path("terminals").isArray()
          || !Set.of("nodes", "edges", "terminals").containsAll(graph.propertyNames())) return false;

      for (var node : graph.path("nodes")) {
        if (!node.propertyNames().equals(Set.of("nodeId", "packageDigest", "operatorType",
            "catalogGeneration", "configJson"))) return false;
      }
      var endpoint = Set.of("nodeId", "portId");
      for (var edge : graph.path("edges")) {
        if (!edge.propertyNames().equals(Set.of("edgeId", "from", "to"))
            || !edge.path("from").propertyNames().equals(endpoint)
            || !edge.path("to").propertyNames().equals(endpoint)) return false;
      }
      for (var terminal : graph.path("terminals")) {
        if (!terminal.propertyNames().equals(Set.of("nodeId", "portId", "mode"))) return false;
      }
      return true;
    }

    private String text(String field) {
      return JsonSupport.string(source.get(field), "/" + field);
    }

    public String readOnlyReason() { return readOnlyReason; }
    public String title() { return text("title"); }
    public String revision() { return text("revision"); }
    public String graphId() { return text("graphId"); }
    public String graphJson() { return text("graphJson"); }
    public String editorStateJson() { return text("editorStateJson"); }

    public String rename(String saveId, String title) {
      if (readOnlyReason != null) throw new WireException("", "lossless save unavailable");
      new Identity(saveId);
      if (title == null || title.isBlank() || title.length() > 256)
        throw new WireException("/title", "invalid title");

      return JsonSupport.write(Map.of("saveId", saveId, "expectedRevision", revision(),
          "title", title, "graphJson", graphJson(), "editorStateJson", editorStateJson()));
    }
  }

  public LegacyDraft readLegacy(String json) {
    return new LegacyDraft(JsonSupport.parse(json));
  }
}
