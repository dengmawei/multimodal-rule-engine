package io.gewu.examples.members;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PortContract.FieldRequirement;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.ValueType.Primitive.*;

/** 关联与统计之间的私有交接。明细消费者不能把本轮变化误读成完整集合。 */
abstract class MemberChanges extends MemberPlan {
  static final ValueType NUMBER = new ValueType.NullableType(FLOAT64);

  static ValueType.ObjectType schema(Map<String, ValueType> types) {
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    types.forEach((key, type) -> fields.put(key, new ValueType.FieldSpec(type, true)));
    return new ValueType.ObjectType(fields);
  }

  static PortContract changes(boolean input, String unit) {
    var rows = new ValueType.ArrayType(schema(Map.of("member", STRING, "before", NUMBER, "after", NUMBER)));
    var port = port("members", input, "COLLECTION", List.of(
        new FieldRequirement("changes", rows, false, unit),
        new FieldRequirement("expectedCount", INT32, false),
        new FieldRequirement("participantCount", INT32, false),
        new FieldRequirement("missing", STRING, false),
        new FieldRequirement("snapshot", STRING, false),
        new FieldRequirement("previous", STRING, false),
        new FieldRequirement("sampleGroup", STRING, false)));
    return new PortContract(port.portId(), port.direction(), port.role(), new PortContract.Cardinality(1, 1),
        port.requirement(), port.outputRule(), null);
  }

  static String origin(FrozenRelation.Roster roster, String field) {
    return "changes/" + roster.digest() + "/" + field;
  }

  static StateDescriptor map(Identity node, String name, Map<String, ValueType> types, int bytes, int entries) {
    return new StateDescriptor(node, name, StateDescriptor.Kind.MAP, GROUP, schema(types), STRING, null,
        new Identity("public-value-json"), new Revision("1"), StateDescriptor.CleanupPolicy.retained(),
        new StateDescriptor.ResourceLimit(bytes, entries));
  }

  static ObjectValue read(StateAccess.MapState map, PublicValue key) {
    var value = map.get(key);
    return value.present() ? object(value.value(), "MEMBER_STATE") : null;
  }

  static long millis(ObjectValue row, String key) {
    return ((Int64Value) row.field(key).value()).value();
  }
}
