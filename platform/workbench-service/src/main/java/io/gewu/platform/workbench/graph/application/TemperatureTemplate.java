package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.PointAdmission;
import java.math.BigDecimal;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

/** 模板修订只持有精确包和公开定义。原图节点名、资源、授权及执行身份不进入重建材料。 */
record TemperatureTemplate(List<GraphPackageBinding> packages, Definition definition) {
  private static final List<String> TYPES = List.of("gewu.point.input", "gewu.member.association",
      "gewu.set.mean", "gewu.result.output");
  private static final List<String> IDS = List.of("input","associate","mean","output");
  private static final List<String> FROM = List.of("reading","members","average");
  private static final List<String> TO = List.of("sample","collection","result");

  record Role(String nodeId, String portId, String field, List<String> bindingFields) {
    Role { bindingFields = List.copyOf(bindingFields); }
  }

  record Range(String nodeId, String min, String max, String unit) {}
  record Parameter(String id, String label, String type, String defaultValue, String constraint, Range range) {}

  /** 角色以新图的稳定标识寻址。字段名来自包端口，绑定字段只声明待填位置，不持有资源值。 */
  record Definition(List<Map<String,String>> inputs, List<Parameter> parameters, List<Map<String,String>> outputs,
                    Map<String,Role> roles, List<LogicalGraph.Edge> edges) {
    Map<String,Object> declarations() {
      return Map.of("inputs",inputs,"parameters",parameters,"outputs",outputs);
    }
  }

  // 原版精确包的不可变契约。扩大范围或改变端口应另建定义，不能重解释历史修订。
  private static final String VALIDITY = "15000";
  private static final Definition ORIGINAL = new Definition(
      List.of(
          Map.of("id","driveTemperature","label","驱动端温度","type","FLOAT64 · ℃","requirement","重新选择机组测点和绑定快照"),
          Map.of("id","pumpGroup","label","泵组成员","type","集合","requirement","成员全部有效后计算")),
      List.of(new Parameter("validForMillis","读数有效期","INT64",VALIDITY,"当前精确包只接受 15 000 ms",
          new Range("associate",VALIDITY,VALIDITY,"ms"))),
      List.of(Map.of("id","meanC","label","机组均温","type","FLOAT64 · ℃",
          "description","每台泵等权，须重新指定规则版本和授权目标")),
      Map.of("driveTemperature",new Role("input","reading","temperature",
                  List.of("snapshot","sourceInstanceId","streamId","streamRevision","parserRevision","templatePointId","fieldPath")),
          "pumpGroup",new Role("associate","members","members",List.of("snapshot","groupId","members")),
          "meanC",new Role("output","result","mean",List.of("ruleVersion","targets"))),
      List.copyOf(edges(IDS)));

  TemperatureTemplate(List<GraphPackageBinding> packages) {
    this(packages, ORIGINAL);
  }

  TemperatureTemplate {
    packages = List.copyOf(packages);
    if (!packages.stream().map(GraphPackageBinding::operatorType).toList().equals(TYPES)
        || !ORIGINAL.equals(definition))
      throw new GraphException("TEMPLATE_REBUILD_UNSUPPORTED",422);
    // 反序列化得到的可变集合不向后续套用共享。
    definition = ORIGINAL;
  }

  static List<TemperatureTemplate> versions(String json) {
    var rows = read(json);
    if (!rows.isArray() || rows.isEmpty() || rows.size()>100)
      throw new GraphException("TEMPLATE_REBUILD_UNSUPPORTED",422);

    try {
      return rows.valueStream().map(row -> {
        // V007 早期版本只有 packages，且只支持这一种固定图。显式空值或未知格式不能回退。
        if (!row.has("definition")) {
          exact(row,"packages");
          return new TemperatureTemplate(List.of(decode(write(row.get("packages")),GraphPackageBinding[].class)));
        }
        return decode(write(row),TemperatureTemplate.class);
      }).toList();
    } catch (JacksonException | IllegalArgumentException invalid) {
      throw new GraphException("TEMPLATE_REBUILD_UNSUPPORTED",422);
    }
  }

  // 规范配置可能把 15000 写成 1.5E+4。按精确十进制值核对，不能经 double 舍入越界值。
  static boolean supportedValidity(String config) {
    var value = new ConfigurationJsonCodec().canonicalize(config).value().values().get("validForMillis");
    return value instanceof DecimalValue number && number.value().compareTo(new BigDecimal(VALIDITY))==0;
  }

  static TemperatureTemplate extract(String space, String revision, PreparedGraphSnapshot snapshot) {
    var plan = GraphPlanStorage.plan(snapshot.analysisJson());
    if (plan == null) throw new GraphException("TEMPLATE_REVIEW_STALE",409);
    PointAdmission.requireTemperatureChain(plan);
    PointAdmission.scope(plan,space);
    var graph = GraphRunPreparation.verifyGraph(snapshot,new Revision(revision),plan);
    var roles = new HashMap<String,LogicalGraph.Node>();
    graph.nodes().forEach(n -> roles.put(n.packageBinding().operatorType(),n));
    var nodes = TYPES.stream().map(roles::get).toList();
    if (!supportedValidity(nodes.get(1).configJson())
        || !plan.terminals().isEmpty() || graph.edges().size()!=3 ||
        !ends(graph.edges()).equals(ends(edges(nodes.stream().map(LogicalGraph.Node::nodeId).toList()))))
      throw new GraphException("TEMPLATE_REBUILD_UNSUPPORTED",422);
    return new TemperatureTemplate(nodes.stream().map(LogicalGraph.Node::packageBinding).toList());
  }

  private static Set<List<LogicalGraph.Endpoint>> ends(List<LogicalGraph.Edge> edges) {
    var result = new HashSet<List<LogicalGraph.Endpoint>>();
    for (var edge : edges) result.add(List.of(edge.from(),edge.to()));
    return result;
  }

  private static List<LogicalGraph.Edge> edges(List<String> ids) {
    var edges = new ArrayList<LogicalGraph.Edge>();
    for (int i=0; i<3; i++) {
      edges.add(new LogicalGraph.Edge("edge-"+i,new LogicalGraph.Endpoint(ids.get(i),FROM.get(i)),
          new LogicalGraph.Endpoint(ids.get(i+1),TO.get(i))));
    }
    return edges;
  }

  List<Map<String,String>> nodes() {
    var nodes = new ArrayList<Map<String,String>>();
    for (int i=0; i<packages.size(); i++) {
      var p = packages.get(i);
      nodes.add(Map.of("nodeId",IDS.get(i),"packageDigest",p.digest(),
          "catalogGeneration",Long.toString(p.generation()),"operatorType",p.operatorType()));
    }
    return nodes;
  }

  /** 另存只认模板声明的参数节点。换包、改标识或存在多个候选时不能按算子名称猜测。 */
  void verifyParameterSource(String graphJson) {
    var range = definition.parameters().get(0).range();
    var binding = packages.get(IDS.indexOf(range.nodeId()));
    var matches = read(graphJson).path("nodes").valueStream()
        .filter(node -> binding.operatorType().equals(string(node,"operatorType"))).toList();
    if (matches.size()!=1) throw new GraphException("TEMPLATE_PARAMETER_INVALID",422);

    var node = matches.get(0);
    if (!range.nodeId().equals(string(node,"nodeId"))
        || !binding.digest().equals(string(node,"packageDigest"))
        || !Long.toString(binding.generation()).equals(string(node,"catalogGeneration"))
        || !supportedValidity(string(node,"configJson")))
      throw new GraphException("TEMPLATE_PARAMETER_INVALID",422);
  }

  /** R0 只表达待配置的编辑意图。无快照、目标、用途或计划，不能直接调试或发布。 */
  PreparedGraphSnapshot initial(String title, String templateId, String revision, JsonNode overrides) {
    var parameter = definition.parameters().get(0);
    String validity = parameter.defaultValue();
    if (overrides != null) {
      if (!overrides.isArray() || overrides.size()!=1) throw new GraphException("TEMPLATE_PARAMETER_INVALID",422);
      var entry = overrides.get(0);
      exact(entry,"id","value");
      validity = string(entry,"value");
      if (!parameter.id().equals(string(entry,"id")) || !parameter.range().min().equals(validity)
          || !parameter.range().max().equals(validity))
        throw new GraphException("TEMPLATE_PARAMETER_INVALID",422);
    }

    var configs = List.of(Map.of("timeField","timestamp","timeUnit","ms"),
        Map.of("memberKey","assetId","selection","LATEST_PER_MEMBER",parameter.id(),Long.parseLong(validity),
            "upperBound","EXCLUSIVE","missing","WAIT_FOR_ALL","trigger","EACH_NEW_SAMPLE"),
        Map.of("method","ARITHMETIC_MEAN","weight","EQUAL_PER_ASSET","valueField","temperature","unit","℃"),
        Map.of("publish","EVERY_RESULT"));
    var nodes = nodes();
    for (int i=0;i<nodes.size();i++) {
      var node = new HashMap<>(nodes.get(i));
      node.put("configJson",write(configs.get(i)));
      nodes.set(i,node);
    }
    var doc = input("scenario","0",title,write(Map.of("nodes",nodes,"edges",definition.edges())),"{}");
    return doc.withAnalysis("PARTIAL",Map.of("status","PARTIAL","diagnostics",List.of(
        Map.of("severity","ERROR","code","BINDING_MISSING","nodeId",definition.roles().get("driveTemperature").nodeId()),
        Map.of("severity","ERROR","code","BINDING_MISSING","nodeId",definition.roles().get("pumpGroup").nodeId()),
        Map.of("severity","ERROR","code","TARGET_SCOPE_DENIED","nodeId",definition.roles().get("meanC").nodeId())),
        "templateSource",Map.of("templateId",templateId,"templateRevision",revision)));
  }
}
