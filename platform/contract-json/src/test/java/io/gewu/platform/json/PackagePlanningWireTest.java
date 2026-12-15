package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PackagePlanningWireTest {
  private static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  private static final Identity RESOURCE = new Identity("units");

  @Test void stableEncodingOrdersEveryObjectIncludingNestedValueAndTypeTags() {
    var record = request();
    Object tree = RecordWire.writeStable(record);
    assertCanonicalOrder(tree);
    String ordinary = PackagePlanningWire.write(record);
    assertEquals(record,PackagePlanningWire.request(ordinary));
    assertThrows(WireException.class,() -> PackagePlanningWire.request(
        ordinary.replace("\"requestId\":", "\"requestId\":\"duplicate\",\"requestId\":")));
  }

  @Test void frozenDigestChangesForResourceValueEvenWithTheSameRevisionAndResourceDigest() {
    var first = request().node();
    var second = node("℉");
    var basis = new Basis(new Identity("install"),new Identity("attempt"),DIGEST);
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var definition = new Definition(config.json(),config.fingerprint(),new PortShape(List.of()));
    assertNotEquals(PackagePlanningWire.discoveryDigest(first,basis,definition),
        PackagePlanningWire.discoveryDigest(second,basis,definition));
  }

  @Test void fieldUnitIsOptionalOnTheWireAndChangesTheFrozenDiscoveryWhenDeclared() {
    var old = new PortContract.FieldRequirement("temperature",ValueType.Primitive.INT64,false);
    var withUnit = new PortContract.FieldRequirement("temperature",ValueType.Primitive.INT64,false,"Cel");
    var legacyWire = JsonSupport.write(RecordWire.writeStable(old));
    assertEquals("{\"nullable\":false,\"path\":\"temperature\",\"type\":{\"data\":\"INT64\",\"kind\":\"primitive\"}}",legacyWire);
    assertEquals(old,RecordWire.read(JsonSupport.parse(legacyWire),PortContract.FieldRequirement.class,""));
    var currentWire = JsonSupport.write(RecordWire.writeStable(withUnit));
    assertEquals(withUnit,RecordWire.read(JsonSupport.parse(currentWire),PortContract.FieldRequirement.class,""));
    assertThrows(WireException.class,() -> RecordWire.read(JsonSupport.parse(currentWire.replace("\"Cel\"","null")),
        PortContract.FieldRequirement.class,""));
    var basis = new Basis(new Identity("install"),new Identity("attempt"),DIGEST);
    var auditedNode = request().node();
    assertNotEquals(PackagePlanningWire.discoveryDigest(auditedNode,basis,unitDefinition(old)),
        PackagePlanningWire.discoveryDigest(auditedNode,basis,unitDefinition(withUnit)));
  }

  private static Definition unitDefinition(PortContract.FieldRequirement field) {
    var config = new ConfigurationJsonCodec().canonicalize("{}");
    var requirement = new PortContract.EventRequirement(Set.of("measurement"),Set.of(EventContract.ChangeMode.APPEND),
        EventContract.TimeDomain.EVENT_TIME,List.of(field),Set.of(),true);
    var input = new PortContract("in",PortContract.Direction.INPUT,"measurement",new PortContract.Cardinality(1,1),
        requirement,PortContract.OutputRule.NONE,null);
    return new Definition(config.json(),config.fingerprint(),new PortShape(List.of(input)));
  }

  @Test void separatelyBoundedDiscoveryRequestAndReplyDoNotShareOneFingerprintPayloadLimit() {
    String raw = "{\"value\":\"" + "c".repeat(55_000) + "\"}";
    var config = new ConfigurationJsonCodec().canonicalize(raw);
    var resource = new ResourceSnapshot(RESOURCE, ResourceSnapshot.Kind.UNIT_DICTIONARY,DIGEST,
        new PublicValue.ObjectValue(Map.of("table",new PublicValue.TextValue("m".repeat(180_000)))),Set.of("read"));
    var node = new Node(new Identity("space"),new Identity("sink"),DIGEST,"test.temperature",new Revision("4"),
        raw,new Context(new Revision("1"),Map.of(RESOURCE,resource)));
    var basis = new Basis(new Identity("install"),new Identity("attempt"),DIGEST);
    var definition = new Definition(config.json(),config.fingerprint(),new PortShape(List.of()));
    var request = new Request(new Identity("request"),PlanningWire.Phase.DISCOVER,node,null,null);
    String requestJson = PackagePlanningWire.write(request);
    var frozen = PackagePlanningWire.discoveryDigest(node,basis,definition);
    var response = new Response(PlanningWire.digest(requestJson),request.phase(),"OK",basis,frozen,definition,null,List.of());
    assertEquals(response,PackagePlanningWire.response(PackagePlanningWire.write(response)));
  }

  private static Request request() {
    var event = new EventContract(new Identity("temperature"),Set.of("measurement"),
        Map.of("count",new EventContract.Field(ValueType.Primitive.INT64,true,null,null)),
        new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("key")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1,Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),true),Set.of());
    var binding = new InputContracts.Binding(new Identity("edge"),new Identity("source"),"out",event);
    return new Request(new Identity("request"),PlanningWire.Phase.RESOLVE,node("℃"),DIGEST,
        new InputContracts(Map.of("in",List.of(binding))));
  }

  private static Node node(String unit) {
    var resource = new ResourceSnapshot(RESOURCE, ResourceSnapshot.Kind.UNIT_DICTIONARY,DIGEST,
        new PublicValue.ObjectValue(Map.of("temperature",new PublicValue.TextValue(unit))),Set.of("read","describe"));
    return new Node(new Identity("space"),new Identity("sink"),DIGEST,"test.temperature",new Revision("4"),
        "{}",new Context(new Revision("1"),Map.of(RESOURCE,resource)));
  }

  private static void assertCanonicalOrder(Object tree) {
    if (tree instanceof Map<?,?> map) {
      var names = map.keySet().stream().map(key -> (String)key).toList();
      assertEquals(names.stream().sorted().toList(), names);
      map.values().forEach(PackagePlanningWireTest::assertCanonicalOrder);
    } else if (tree instanceof List<?> values) {
      values.forEach(PackagePlanningWireTest::assertCanonicalOrder);
    }
  }
}
