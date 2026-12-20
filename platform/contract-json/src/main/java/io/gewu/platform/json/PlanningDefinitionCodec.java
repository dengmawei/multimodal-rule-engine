package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.PortShape;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** 只投影随包定义的规划字段，端口和事件声明复用公共类型的严格解码。 */
public final class PlanningDefinitionCodec {
  private static final int PORT_LIMIT = 256;
  private static final String INPUT = "/inputPorts";
  private static final String OUTPUT = "/outputPorts";
  private static final String FIXED = "/fixedOutputContracts";

  public record Definition(PortShape fixedPorts, Map<String, EventContract> fixedOutputs) {
    public Definition { fixedOutputs = Map.copyOf(fixedOutputs); }
  }

  /** 构建固定端口包时复用规划协议的类型编码，避免随包声明与实际规划回执分叉。 */
  public String write(String operatorType, String displayName, Definition definition) {
    var ports = definition.fixedPorts().ports();
    var result = new LinkedHashMap<String, Object>();
    result.put("operatorType", operatorType);
    result.put("displayName", displayName);
    result.put("inputPorts", RecordWire.writeStable(ports.stream()
        .filter(p -> p.direction() == PortContract.Direction.INPUT).toList()));
    result.put("outputPorts", RecordWire.writeStable(ports.stream()
        .filter(p -> p.direction() == PortContract.Direction.OUTPUT).toList()));
    result.put("fixedOutputContracts", RecordWire.writeStable(definition.fixedOutputs()));
    String json = JsonSupport.write(result);
    read(json, operatorType, false);
    return json;
  }

  public Definition read(String json, String operatorType, boolean dynamic) {
    var root = JsonSupport.parse(json);
    if (!root.isObject()) throw new WireException("", "operator definition object required");
    if (!operatorType.equals(JsonSupport.string(root.get("operatorType"), "/operatorType")))
      throw new WireException("/operatorType", "OPERATOR_TYPE_MISMATCH", "definition type differs from manifest");
    var contracts = fixedOutputs(root.get("fixedOutputContracts"));
    // 旧动态包可以保留目录提示。运行时发现决定本次端口集合及输出规则。
    if (dynamic) return new Definition(null, contracts);

    var inputs = ports(root.get("inputPorts"), INPUT);
    var outputs = ports(root.get("outputPorts"), OUTPUT);
    if (inputs.size() + outputs.size() > PORT_LIMIT) throw new WireException(OUTPUT, "too many declared ports");
    var ports = new ArrayList<PortContract>(inputs.size() + outputs.size());
    var ids = new HashSet<String>();
    append(ports, ids, inputs, INPUT, PortContract.Direction.INPUT);
    append(ports, ids, outputs, OUTPUT, PortContract.Direction.OUTPUT);
    var declaredFixed = new HashSet<String>();
    for (var port : ports) {
      if (port.outputRule() != PortContract.OutputRule.FIXED) continue;
      declaredFixed.add(port.portId());
      if (!contracts.containsKey(port.portId()))
        throw new WireException(JsonSupport.child(FIXED, port.portId()), "FIXED_OUTPUT_CONTRACT_REQUIRED",
            "fixed output must declare its exact event contract");
    }
    for (var port : contracts.keySet())
      if (!declaredFixed.contains(port))
        throw new WireException(JsonSupport.child(FIXED, port), "contract entry must belong to a fixed output port");
    try { return new Definition(new PortShape(ports), contracts); }
    catch (IllegalArgumentException invalid) { throw new WireException(OUTPUT, "inherited input port is absent"); }
  }

  private static List<JsonNode> ports(JsonNode node, String pointer) {
    if (node == null)
      throw new WireException(pointer, "PLANNING_FIXED_PORTS_REQUIRED", "explicit port array required");
    if (!node.isArray() || node.size() > PORT_LIMIT) throw new WireException(pointer, "bounded port array required");
    var result = new ArrayList<JsonNode>(node.size());
    node.forEach(result::add);
    return result;
  }

  private static void append(List<PortContract> result, Set<String> ids, List<JsonNode> entries,
      String pointer, PortContract.Direction direction) {
    for (int i = 0; i < entries.size(); i++) {
      var location = pointer + "/" + i;
      var port = (PortContract)RecordWire.read(entries.get(i), PortContract.class, location);
      if (port == null) throw new WireException(location, "port declaration required");
      if (port.direction() != direction) throw new WireException(location + "/direction", "wrong port direction");
      if (!ids.add(port.portId())) throw new WireException(location + "/portId", "duplicate port identity");
      result.add(port);
    }
  }

  private static Map<String, EventContract> fixedOutputs(JsonNode node) {
    if (node == null) return Map.of();
    if (!node.isObject() || node.size() > PORT_LIMIT) throw new WireException(FIXED, "bounded contract object required");
    var result = new LinkedHashMap<String, EventContract>();
    for (var port : node.propertyNames()) {
      var path = JsonSupport.child(FIXED, port);
      try { new Identity(port); }
      catch (IllegalArgumentException invalid) { throw new WireException(path, "invalid output port identity"); }
      var contract = (EventContract)RecordWire.read(node.get(port), EventContract.class, path);
      if (contract == null) throw new WireException(path, "event contract required");
      result.put(port, contract);
    }
    return result;
  }
}
