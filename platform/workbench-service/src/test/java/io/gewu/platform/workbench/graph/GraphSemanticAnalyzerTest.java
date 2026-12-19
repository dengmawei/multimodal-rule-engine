package io.gewu.platform.workbench.graph;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.sdk.*;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GraphSemanticAnalyzerTest {
  private static final GraphPackageBinding PACKAGE = new GraphPackageBinding(
      PackageDigest.ofBytes(new byte[]{1}).value(), "gewu.test.node", 3);
  private static final EventContract MEASUREMENT = event(EventContract.ChangeMode.APPEND);

  @Test void propagatesDistinctEdgesAndTheirContractsByStableInputPort() throws Exception {
    var fake = new Planner(Map.of("s1", source(1), "s2", source(1),
        "sink", new PortShape(List.of(input("input", 2, 2)))));
    var result = analyze(fake, List.of("sink","s2","s1"), edge("b","s1","out","sink","input"), edge("a","s2","out","sink","input"));
    assertTrue(result.issues().isEmpty());
    assertEquals(List.of("s1","s2","sink"), List.copyOf(result.nodes().keySet()));
    var bindings = fake.inputs.get("sink").byPort().get("input");
    assertEquals(List.of(new Identity("a"),new Identity("b")), bindings.stream().map(InputContracts.Binding::edgeId).toList());
    assertEquals(List.of(new Identity("s2"),new Identity("s1")), bindings.stream().map(InputContracts.Binding::upstreamNodeId).toList());
    assertEquals(Map.of("a",MEASUREMENT,"b",MEASUREMENT),result.edgeContracts());
  }

  @Test void oneRejectedNodeBlocksOnlyItsDependentBranchAndDoesNotFabricateMissingFields() throws Exception {
    var fake = new Planner(Map.of("reject",source(1),"dependent",sink(1),"healthy",source(1),"receiver",sink(1)));
    fake.reject = "reject";
    var result = analyze(fake, List.of("dependent","healthy","receiver","reject"),
        edge("bad","reject","out","dependent","input"), edge("good","healthy","out","receiver","input"));
    assertEquals(Set.of("healthy","receiver"), result.nodes().keySet());
    assertEquals(Set.of("good"), result.edgeContracts().keySet());
    assertEquals(List.of("PACKAGE_CONFIG_REJECTED","BLOCKED_BY_UPSTREAM"), result.issues().stream().map(Issue::code).toList());
    assertEquals("bad",result.issues().get(1).edgeId());
    assertFalse(fake.inputs.containsKey("dependent"));
  }

  @Test void locatesDirectionAndRequiredConnectionFailuresBeforeResolve() throws Exception {
    var fake = new Planner(Map.of("a",sink(0),"b",sink(1),"c",sink(1),
        "d",new PortShape(List.of(input("input",0,1),out(0)))));
    var result = analyze(fake, List.of("a","b","c","d"),
        edge("wrong-source","a","input","b","input"), edge("wrong-target","d","out","c","unknown"));
    assertTrue(has(result,"EDGE_SOURCE_PORT_DIRECTION","a","wrong-source","input"));
    assertTrue(has(result,"EDGE_TARGET_PORT_NOT_FOUND","c","wrong-target","unknown"));
    assertFalse(fake.inputs.containsKey("b"));
    assertFalse(fake.inputs.containsKey("c"));
    assertTrue(fake.inputs.keySet().containsAll(Set.of("a","d")));
    var noInput = analyze(new Planner(Map.of("sink",sink(1))),List.of("sink"));
    assertTrue(has(noInput,"INPUT_CARDINALITY","sink",null,"input"));
  }

  @Test void refusesAnUpsertEdgeToAppendInputAndRetainsIndependentProofs() throws Exception {
    var fake = new Planner(Map.of("updater",new PortShape(List.of(out(1,EventContract.ChangeMode.UPSERT))),"append",sink(1)));
    fake.events.put("updater",event(EventContract.ChangeMode.UPSERT));
    var result = analyze(fake,List.of("append","updater"),edge("change","updater","out","append","input"));
    assertTrue(has(result,"INPUT_EVENT_INCOMPATIBLE","append","change","input"));
    assertEquals(Set.of("updater"),result.nodes().keySet());
    assertTrue(result.edgeContracts().isEmpty());
  }

  @Test void incompatibleKindStillIdentifiesTheMissingCollectionField() throws Exception {
    var members = new PortContract.FieldRequirement("members", new ValueType.ArrayType(ValueType.Primitive.FLOAT64),
        false, "℃");
    var requirement = new PortContract.EventRequirement(Set.of("complete-set"), Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME, List.of(members), Set.of("ORIGINAL_VALID"), true);
    var input = new PortContract("collection", PortContract.Direction.INPUT, "collection",
        new PortContract.Cardinality(1, 1), requirement, PortContract.OutputRule.NONE, null);
    var planner = new Planner(Map.of("input", source(1), "mean", new PortShape(List.of(input))));
    var result = analyze(planner, List.of("input", "mean"), edge("wrong", "input", "out", "mean", "collection"));
    assertEquals(List.of(new Issue("INPUT_EVENT_INCOMPATIBLE", "mean", "wrong", "collection", "members", null)),
        result.issues());
    assertFalse(planner.inputs.containsKey("mean"));
  }

  @Test void unitAndTypeMismatchPointToTheExactFieldAndBlockOnlyTheConsumer() throws Exception {
    var field = new PortContract.FieldRequirement("temperature",new ValueType.DecimalType(18,2),false,"Cel");
    var requirement = new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(field),Set.of("ORIGINAL_VALID"),true);
    var in = new PortContract("input",PortContract.Direction.INPUT,"measurement",new PortContract.Cardinality(1,1),
        requirement,PortContract.OutputRule.NONE,null);
    var edge = edge("measurement","source","out","sink","input");
    var variants = new LinkedHashMap<EventContract.Field,String>();
    variants.put(new EventContract.Field(field.type(),true,"K",null),"INPUT_FIELD_UNIT_MISMATCH");
    variants.put(new EventContract.Field(field.type(),true,null,null),"INPUT_FIELD_UNIT_MISMATCH");
    variants.put(new EventContract.Field(ValueType.Primitive.INT64,true,"Cel",null),"INPUT_FIELD_TYPE_MISMATCH");
    variants.put(new EventContract.Field(field.type(),true,"Cel",null),null);
    for (var variant : variants.entrySet()) {
      var planner = new Planner(Map.of("source",source(1),"sink",new PortShape(List.of(in))));
      var event = MEASUREMENT;
      planner.events.put("source",new EventContract(event.contractId(),event.recordKinds(),Map.of("temperature",variant.getKey()),
          event.keySemantics(),event.timeSemantics(),event.changeSemantics(),event.qualityCodes()));
      var result = analyze(planner,List.of("sink","source"),edge);
      if (variant.getValue()==null) {
        assertTrue(result.issues().isEmpty());
        assertEquals(Set.of("source","sink"),result.nodes().keySet());
      } else {
        assertEquals(new GraphSemanticAnalyzer.Issue(variant.getValue(),"sink","measurement","input","temperature",null),
            assertDoesNotThrow(() -> result.issues().get(0)));
        assertEquals(Set.of("source"),result.nodes().keySet());
        assertFalse(planner.inputs.containsKey("sink"));
      }
    }
  }

  @Test void rejectsChangedNodeBindingAndTaintsAnOptionalInputOnUnresolvedDraftEdges() throws Exception {
    var fake = new Planner(Map.of("a",source(1),"b",sink(0),"optional",sink(0)));
    fake.forge = "a";
    var result = analyze(fake, List.of("a","b","optional"),
        edge("provenance","a","out","b","input"),edge("dangling","absent","out","optional","input"));
    assertTrue(has(result,"NODE_RESOLUTION_BINDING_MISMATCH","a",null,null));
    assertTrue(has(result,"BLOCKED_BY_UPSTREAM","b","provenance","input"));
    assertTrue(has(result,"EDGE_SOURCE_NOT_FOUND","absent","dangling","out"));
    assertFalse(fake.inputs.containsKey("optional"));
    assertTrue(result.nodes().isEmpty());
  }

  @Test void rejectsResolutionFromAnotherValidationAttemptEvenWithTheSameDigest() throws Exception {
    var fake = new Planner(Map.of("a",source(1),"b",sink(1)));
    fake.changedAttempt = "a";
    var result = analyze(fake,List.of("a","b"),edge("data","a","out","b","input"));
    assertTrue(has(result,"NODE_RESOLUTION_BINDING_MISMATCH","a",null,null));
    assertTrue(has(result,"BLOCKED_BY_UPSTREAM","b","data","input"));
    assertTrue(result.edgeContracts().isEmpty());
  }

  @Test void invalidDestinationNeitherConsumesNorSatisfiesOutputCardinality() throws Exception {
    var shape = new PortShape(List.of(port("out",PortContract.Direction.OUTPUT,1,1,
        EventContract.ChangeMode.APPEND,PortContract.OutputRule.RESOLVED)));
    var bad = edge("invalid","a","out","c","unknown");
    var both = analyze(new Planner(Map.of("a",shape,"b",sink(1),"c",sink(0))),List.of("a","b","c"),
        edge("known","a","out","b","input"), bad);
    assertTrue(has(both,"EDGE_TARGET_PORT_NOT_FOUND","c","invalid","unknown"));
    assertFalse(has(both,"OUTPUT_CARDINALITY","a",null,"out"));
    var onlyBad = analyze(new Planner(Map.of("a",shape,"c",sink(0))),List.of("a","c"),bad);
    assertTrue(has(onlyBad,"OUTPUT_CARDINALITY","a",null,"out"));
  }

  @Test void unresolvedPeerDoesNotHideOtherKnownIncompatibilitiesOrUsableEdgeProofs() throws Exception {
    var fake = new Planner(Map.of("reject",source(1),"valid",source(1),
        "updater",new PortShape(List.of(out(1,EventContract.ChangeMode.UPSERT))),
        "mix",new PortShape(List.of(input("input",3,3)))));
    fake.reject = "reject";
    fake.events.put("updater",event(EventContract.ChangeMode.UPSERT));
    var result = analyze(fake,List.of("reject","valid","updater","mix"),
        edge("first","reject","out","mix","input"),edge("second","updater","out","mix","input"),
        edge("third","valid","out","mix","input"));
    assertTrue(has(result,"BLOCKED_BY_UPSTREAM","mix","first","input"));
    assertTrue(has(result,"INPUT_EVENT_INCOMPATIBLE","mix","second","input"));
    assertEquals(Map.of("third",MEASUREMENT),result.edgeContracts());
    assertFalse(fake.inputs.containsKey("mix"));
  }

  @Test void rejectsAnInheritedOutputThatChangesTheActualInputContract() throws Exception {
    var output = out(1);
    var inherit = new PortContract("out",output.direction(),output.role(),output.connections(),output.requirement(),
        PortContract.OutputRule.INHERIT,"input");
    var fake = new Planner(Map.of("up",source(1),"middle",new PortShape(List.of(input("input",1,1),inherit)),"down",sink(1)));
    var event = MEASUREMENT;
    fake.events.put("middle",new EventContract(event.contractId(),event.recordKinds(),event.fields(),event.keySemantics(),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",2,Map.of()),
        event.changeSemantics(),event.qualityCodes()));
    var result = analyze(fake,List.of("up","middle","down"),
        edge("start","up","out","middle","input"),edge("finish","middle","out","down","input"));
    assertTrue(has(result,"INHERITED_CONTRACT_MISMATCH","middle",null,"out"));
    assertTrue(has(result,"BLOCKED_BY_UPSTREAM","down","finish","input"));
    assertEquals(Set.of("up"),result.nodes().keySet());
  }

  @Test void preservesKnownPortDiagnosticsWhenTheOtherEndpointIsMissing() throws Exception {
    var result = analyze(new Planner(Map.of("a",source(0))),List.of("a"),
        edge("dangling","a","bad","missing","in"));
    assertTrue(has(result,"EDGE_TARGET_NOT_FOUND","missing","dangling","in"));
    assertTrue(has(result,"EDGE_SOURCE_PORT_NOT_FOUND","a","dangling","bad"));
    assertEquals(Set.of("a"),result.nodes().keySet());
  }

  @Test void invalidWireResolutionDoesNotAbortIndependentNodes() throws Exception {
    var fake = new Planner(Map.of("a",source(1),"b",sink(1),"z",sink(0)));
    fake.badWire = "a";
    var result = analyze(fake,List.of("a","b","z"),edge("link","a","out","b","input"));
    assertTrue(has(result,"NODE_RESOLUTION_BINDING_MISMATCH","a",null,null));
    assertTrue(has(result,"BLOCKED_BY_UPSTREAM","b","link","input"));
    assertEquals(Set.of("z"),result.nodes().keySet());
  }

  @Test void portPresentationOrderCannotChangeTheGraphResult() throws Exception {
    var a = input("alpha",0,1);
    var b = input("beta",0,1);
    var first = analyze(new Planner(Map.of("x",new PortShape(List.of(a,b)))),List.of("x"));
    var second = analyze(new Planner(Map.of("x",new PortShape(List.of(b,a)))),List.of("x"));
    assertEquals(first,second);
  }

  private static boolean has(Result result,String code,String node,String edge,String port) {
    return result.issues().stream().anyMatch(i -> i.code().equals(code) && Objects.equals(node,i.nodeId())
        && Objects.equals(edge,i.edgeId()) && Objects.equals(port,i.portId()));
  }

  private static Result analyze(Planner fake,List<String> nodes, LogicalGraph.Edge... edges) throws InterruptedException {
    var graph = new LogicalGraph(nodes.stream().map(id -> new LogicalGraph.Node(id,PACKAGE,"{}")).toList(),List.of(edges));
    return new GraphSemanticAnalyzer().analyze(graph,fake);
  }
  private static LogicalGraph.Edge edge(String id,String src,String out,String dst,String in) {
    return new LogicalGraph.Edge(id,new LogicalGraph.Endpoint(src,out),new LogicalGraph.Endpoint(dst,in));
  }
  private static PortShape source(int min) { return new PortShape(List.of(out(min))); }
  private static PortShape sink(int min) { return new PortShape(List.of(input("input",min,1))); }
  private static PortContract out(int min) { return out(min,EventContract.ChangeMode.APPEND); }
  private static PortContract out(int min,EventContract.ChangeMode mode) {
    return port("out",PortContract.Direction.OUTPUT,min,2,mode,PortContract.OutputRule.RESOLVED);
  }
  private static PortContract input(String id,int min,int max) {
    return port(id,PortContract.Direction.INPUT,min,max,EventContract.ChangeMode.APPEND,PortContract.OutputRule.NONE);
  }
  private static PortContract port(String id,PortContract.Direction direction,int min,int max,
      EventContract.ChangeMode mode,PortContract.OutputRule rule) {
    var requirement = new PortContract.EventRequirement(Set.of("measurement"),Set.of(mode),
        EventContract.TimeDomain.EVENT_TIME,List.of(),Set.of("ORIGINAL_VALID"),true);
    return new PortContract(id,direction,"measurement",new PortContract.Cardinality(min,max),requirement,rule,null);
  }
  private static EventContract event(EventContract.ChangeMode mode) {
    return new EventContract(new Identity("temp"),Set.of("measurement"),Map.of(),
        new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1L,Map.of()),
        new EventContract.ChangeSemantics(Set.of(mode),List.of("entityKey"),true),Set.of("ORIGINAL_VALID"));
  }

  private static final class Planner implements NodePlanner {
    final Map<String,PortShape> shapes;
    final Map<String,InputContracts> inputs = new LinkedHashMap<>();
    final Map<String,EventContract> events = new HashMap<>();
    String reject;
    String forge;
    String changedAttempt;
    String badWire;
    Planner(Map<String,PortShape> shapes) { this.shapes = shapes; }
    public Reply<Discovery> discover(LogicalGraph.Node node) {
      if (node.nodeId().equals(reject)) return new Reply<>("PACKAGE_CONFIG_REJECTED",null,List.of());
      var config = new ConfigurationJsonCodec().canonicalize(node.configJson());
      return new Reply<>("OK",new Discovery(node.nodeId(),node.packageBinding(),new Identity("attempt"),
          config.json(),config.fingerprint(),shapes.get(node.nodeId()),PackageDigest.ofBytes(new byte[]{3})),List.of());
    }
    public Reply<Resolution> resolve(Discovery discovery,InputContracts input) {
      if (discovery.nodeId().equals(badWire))
        throw new io.gewu.platform.json.WireException("", "invalid response fixture");
      inputs.put(discovery.nodeId(),input);
      var output = new TreeMap<String,EventContract>();
      var event = events.getOrDefault(discovery.nodeId(),MEASUREMENT);
      for (var port : discovery.ports().ports())
        if (port.direction() == PortContract.Direction.OUTPUT) output.put(port.portId(),event);
      var requirements = new NodeRequirements(new NodeRequirements.Partition(null,null),
          new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,new Identity("event"),true,false),
          new Identity("ordered"),NodeRequirements.AsyncMode.NONE,event.changeSemantics().modes(),
          new Identity("append"),new Identity("default"));
      var config = new ConfigurationJsonCodec().canonicalize(discovery.canonicalConfigJson());
      var nodeId = discovery.nodeId().equals(forge) ? "forged" : discovery.nodeId();
      var resolved = new ResolvedNode(new Identity(nodeId),discovery.binding().operatorType(),
          new PackageDigest(discovery.binding().digest()),new ConfigView(config.value()),config.fingerprint(),
          discovery.ports(),output,List.of(),requirements,Map.of(),Set.of(),List.of());
      var attempt = discovery.nodeId().equals(changedAttempt) ? new Identity("other-attempt") : discovery.validationAttempt();
      return new Reply<>("OK",new Resolution(discovery.binding(),attempt,resolved),List.of());
    }
  }
}
