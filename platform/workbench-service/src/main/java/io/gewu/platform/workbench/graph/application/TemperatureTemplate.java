package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.contracts.PublicValue.DecimalValue;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.PointAdmission;
import java.math.BigDecimal;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

/** 首个可重建的模板族。只保留精确包身份，按固定角色重建连线，禁止透传原图 JSON 或用户自定义 ID。 */
record TemperatureTemplate(List<GraphPackageBinding> packages) {
  private static final List<String> TYPES = List.of("gewu.point.input", "gewu.member.association",
      "gewu.set.mean", "gewu.result.output");
  private static final List<String> IDS = List.of("input","associate","mean","output");
  private static final List<String> FROM = List.of("reading","members","average");
  private static final List<String> TO = List.of("sample","collection","result");

  TemperatureTemplate {
    packages = List.copyOf(packages);
    if (!packages.stream().map(GraphPackageBinding::operatorType).toList().equals(TYPES))
      throw new GraphException("TEMPLATE_REBUILD_UNSUPPORTED",422);
  }

  // 规范配置可能把 15000 写成 1.5E+4。按精确十进制值核对，不能经 double 舍入越界值。
  static boolean supportedValidity(String config) {
    var value = new ConfigurationJsonCodec().canonicalize(config).value().values().get("validForMillis");
    return value instanceof DecimalValue number && number.value().compareTo(BigDecimal.valueOf(15000))==0;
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

  static Map<String,Object> declarations() {
    return Map.of("inputs",List.of(
        Map.of("id","driveTemperature","label","驱动端温度","type","FLOAT64 · ℃","requirement","重新选择机组测点和绑定快照"),
        Map.of("id","pumpGroup","label","泵组成员","type","集合","requirement","成员全部有效后计算")),
        "parameters",List.of(Map.of("id","validForMillis","label","读数有效期","type","INT64",
            "defaultValue","15000","constraint","当前精确包只接受 15 000 ms",
            "range",Map.of("nodeId","associate","min","15000","max","15000","unit","ms"))),
        "outputs",List.of(Map.of("id","meanC","label","机组均温","type","FLOAT64 · ℃",
            "description","每台泵等权，须重新指定规则版本和授权目标")));
  }

  /** R0 只表达待配置的编辑意图。无快照、目标、用途或计划，不能直接调试或发布。 */
  PreparedGraphSnapshot initial(String title, String templateId, String revision) {
    var configs = List.of(Map.of("timeField","timestamp","timeUnit","ms"),
        Map.of("memberKey","assetId","selection","LATEST_PER_MEMBER","validForMillis",15000,
            "upperBound","EXCLUSIVE","missing","WAIT_FOR_ALL","trigger","EACH_NEW_SAMPLE"),
        Map.of("method","ARITHMETIC_MEAN","weight","EQUAL_PER_ASSET","valueField","temperature","unit","℃"),
        Map.of("publish","EVERY_RESULT"));
    var nodes = new ArrayList<Map<String,String>>();
    for (int i=0;i<4;i++) {
      var p = packages.get(i);
      nodes.add(Map.of("nodeId",IDS.get(i),"packageDigest",p.digest(),"catalogGeneration",Long.toString(p.generation()),
          "operatorType",p.operatorType(),"configJson",write(configs.get(i))));
    }
    var doc = input("scenario","0",title,write(Map.of("nodes",nodes,"edges",edges(IDS))),"{}");
    return doc.withAnalysis("PARTIAL",Map.of("status","PARTIAL","diagnostics",List.of(
        Map.of("severity","ERROR","code","BINDING_MISSING","nodeId","input"),
        Map.of("severity","ERROR","code","TARGET_SCOPE_DENIED","nodeId","output")),
        "templateSource",Map.of("templateId",templateId,"templateRevision",revision)));
  }
}
