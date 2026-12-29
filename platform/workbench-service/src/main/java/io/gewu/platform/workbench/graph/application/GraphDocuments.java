package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.core.*;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

/** 工作台草稿持久格式。节点配置作为 JSON 文本传输，避免前端或通用树读取截断精确数字。 */
public final class GraphDocuments {
  public static final int MAX_BYTES = 1_048_576;
  private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
          .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
              .maxStringLength(MAX_BYTES).maxNumberLength(256).build())
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
      .build();

  private GraphDocuments() {}

  public record DraftInput(String saveId, Revision expected, String title, String graphJson, String editorStateJson,
      LogicalGraph graph, List<TerminalSpec> terminals, HttpReceipt alarmDelivery) {
    public DraftInput(String saveId, Revision expected, String title, String graphJson, String editorStateJson,
                      LogicalGraph graph, List<TerminalSpec> terminals) {
      this(saveId, expected, title, graphJson, editorStateJson, graph, terminals, null);
    }

    public DraftInput {
      new Identity(saveId);
      Objects.requireNonNull(expected);
      if (title == null || title.isBlank() || title.length() > 256 || !utf8(title))
        throw new IllegalArgumentException("bounded graph title required");
      terminals = List.copyOf(terminals);
    }

    public List<GraphPackageBinding> bindings() {
      return graph.nodes().stream().map(LogicalGraph.Node::packageBinding).distinct().toList();
    }

    public PreparedGraphSnapshot withAnalysis(String status, Object analysis) {
      return new PreparedGraphSnapshot(title,graphJson,editorStateJson,write(analysis),status);
    }
  }

  public static DraftInput input(String saveId, String revision, String title, String graphJson, String editorStateJson) {
    var graph = read(graphJson);
    var fields = graph.isObject() ? new HashSet<>(graph.propertyNames()) : Set.<String>of();
    if (!(fields.equals(Set.of("nodes","edges")) || fields.equals(Set.of("nodes","edges","terminals"))
        || fields.equals(Set.of("nodes","edges","terminals","alarmDelivery"))))
      throw new IllegalArgumentException("unexpected graph fields");
    var configs = new ConfigurationJsonCodec();
    var nodes = new ArrayList<LogicalGraph.Node>();
    var nodeJson = new ArrayList<Map<String,String>>();
    for (var node : array(graph.get("nodes"),32)) {
      exact(node,"nodeId","packageDigest","operatorType","catalogGeneration","configJson");
      var id = string(node,"nodeId");
      var type = string(node,"operatorType");
      var generation = new Revision(string(node,"catalogGeneration"));
      var binding = new GraphPackageBinding(string(node,"packageDigest"),type,Long.parseLong(generation.value()));
      var config = configs.canonicalize(string(node,"configJson")).json();
      nodes.add(new LogicalGraph.Node(id,binding,config));
      nodeJson.add(Map.of("nodeId",id,"packageDigest",binding.digest(),"operatorType",type,
          "catalogGeneration",generation.value(),"configJson",config));
    }
    var edges = new ArrayList<LogicalGraph.Edge>();
    for (var edge : array(graph.get("edges"),128)) {
      exact(edge,"edgeId","from","to");
      edges.add(new LogicalGraph.Edge(string(edge,"edgeId"),endpoint(edge.get("from")),endpoint(edge.get("to"))));
    }
    var terminals = new ArrayList<TerminalSpec>();
    var terminalJson = new ArrayList<Map<String,String>>();
    if (graph.has("terminals")) {
      for (var terminal : array(graph.get("terminals"),32)) {
        String node = string(terminal,"nodeId"), port = string(terminal,"portId");
        var mode = TerminalMode.valueOf(string(terminal,"mode"));
        var output = new PortRef(new Identity(node), new Identity(port));
        if (mode == TerminalMode.HTTP_RECEIPT) {
          // HTTP 仅用于显式保存的功率原图。通用图、其他场景和混合终点不进入资源解析。
          exact(terminal,"nodeId","portId","mode","targetId","bindingRevision","resourceDigest");
          var receipt = new HttpReceipt(new Identity(string(terminal, "targetId")),
              new Revision(string(terminal, "bindingRevision")), new PackageDigest(string(terminal, "resourceDigest")));
          var scope = ScenarioForms.scope(editorStateJson);
          if (graph.get("terminals").size() != 1 || !"integral".equals(node) || !"out".equals(port)
              || scope == null || scope.selection().kind() != ScenarioForms.Kind.POWER
              || !scope.targets().equals(List.of(new ScenarioForms.Target(receipt.targetId().value(),
                  receipt.bindingRevision().value()))))
            throw new IllegalArgumentException("POWER_TARGET_MISMATCH");
          terminals.add(new TerminalSpec(output, mode, receipt));
          terminalJson.add(Map.of("nodeId",node,"portId",port,"mode",mode.name(),
              "targetId",receipt.targetId().value(),"bindingRevision",receipt.bindingRevision().value(),
              "resourceDigest",receipt.resourceDigest().value()));
        } else {
          exact(terminal,"nodeId","portId","mode");
          terminals.add(new TerminalSpec(output,mode));
          terminalJson.add(Map.of("nodeId",node,"portId",port,"mode",mode.name()));
        }
      }
    }
    var logical = new LogicalGraph(nodes, edges);
    var document = new TreeMap<String, Object>();
    document.put("nodes", nodeJson);
    document.put("edges", edges);
    document.put("terminals", terminalJson);
    // 旧图保持原三字段及摘要。告警外发是中间端口的额外责任，不替换计数终点或映射连线。
    HttpReceipt delivery = null;
    if (graph.has("alarmDelivery")) {
      delivery = AlarmOutput.readDelivery(graph.get("alarmDelivery"), logical, terminals, editorStateJson);
      document.put("alarmDelivery", AlarmOutput.document(delivery));
    }
    var canonical = write(document);
    return new DraftInput(saveId,new Revision(revision),title,canonical,configs.canonicalize(editorStateJson).json(),
        logical,terminals,delivery);
  }

  private static LogicalGraph.Endpoint endpoint(JsonNode endpoint) {
    exact(endpoint,"nodeId","portId");
    return new LogicalGraph.Endpoint(string(endpoint,"nodeId"),string(endpoint,"portId"));
  }

  private static JsonNode array(JsonNode node,int limit) {
    if (node == null || !node.isArray() || node.size() > limit)
      throw new IllegalArgumentException("bounded graph array required");
    return node;
  }

  public static void exact(JsonNode node,String... fields) {
    if (node == null || !node.isObject() || !new HashSet<>(node.propertyNames()).equals(Set.of(fields)))
      throw new IllegalArgumentException("unexpected request fields");
  }

  public static String string(JsonNode node,String field) {
    var value = node.get(field);
    if (value == null || !value.isString() || !utf8(value.stringValue()))
      throw new IllegalArgumentException("valid string field required");
    return value.stringValue();
  }

  private static boolean utf8(String value) {
    return StandardCharsets.UTF_8.newEncoder().canEncode(value);
  }

  public static JsonNode read(String value) {
    if (value == null || value.length() > MAX_BYTES || value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
      throw new IllegalArgumentException("graph document limit");
    return JSON.readTree(value);
  }

  public static <T> T decode(String value,Class<T> type) {
    return JSON.treeToValue(read(value),type);
  }

  public static String write(Object value) { return JSON.writeValueAsString(value); }
}
