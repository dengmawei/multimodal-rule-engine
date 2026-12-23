package io.gewu.examples.output;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 配置只引用一条边与一个绑定。字段名属于业务契约，展示名和数组位置不能用作字段身份。 */
record OutputMapping(Identity version, Identity target, Revision revision, boolean point,
    Identity sourceNode, Identity sourcePort, SamplingPort.Structure structure,
    List<Column> fields, String mode, long period) {
  record Column(String source, String name, ObjectValue spec, ValueType type, String unit) {}

  static void require(boolean condition, String code) {
    if (!condition) throw new IllegalArgumentException(code);
  }

  static String text(ObjectValue object, String name) {
    if (object.values().get(name) instanceof TextValue text) return text.value();
    throw new IllegalArgumentException("OUTPUT_TEXT_REQUIRED");
  }

  static long positive(ObjectValue object, String name) {
    if (object.values().get(name) instanceof DecimalValue n) {
      long value = n.value().longValueExact();
      if (value > 0) return value;
    }
    throw new IllegalArgumentException("OUTPUT_LIMIT_REQUIRED");
  }

  static OutputMapping read(ConfigView config) {
    var c = config.value();
    var kind = text(c, "kind");
    require(Set.of("POINT", "HTTP").contains(kind), "OUTPUT_TARGET_KIND");
    boolean point = kind.equals("POINT");
    var structure = SamplingPort.Structure.valueOf(text(c, "structure"));
    var mode = text(c, "publish");
    require(Set.of("EVERY_RESULT", "ON_CHANGE", "PERIODIC").contains(mode), "OUTPUT_POLICY");
    require(!point || structure != SamplingPort.Structure.COLLECTION, "POINT_SCALAR_REQUIRED");
    require(!point || mode.equals("EVERY_RESULT"), "POINT_EVERY_RESULT_REQUIRED");

    var fields = new ArrayList<Column>();
    var names = new HashSet<String>();
    var sources = new HashSet<String>();
    int arrays = 0;
    for (var item : ((ListValue) c.field("fields").value()).values()) {
      var field = (ObjectValue) item;
      var source = new Identity(text(field, "source")).value();
      require(!Set.of("sampleGroup", "changedRoles", "fieldTimes", "fieldErrors", "pointId").contains(source),
          "OUTPUT_BUSINESS_FIELD_REQUIRED");
      var name = new Identity(text(field, "name")).value();
      require(names.add(name) && sources.add(source), "OUTPUT_DUPLICATE_FIELD");
      var spec = (ObjectValue) field.field("spec").value();
      String unit = spec.field("unit").present() ? text(spec, "unit") : null;
      var type = typeOf(spec);
      if (type instanceof ValueType.ArrayType) arrays++;
      fields.add(new Column(source, name, spec, type, unit));
    }
    require(!fields.isEmpty() && fields.size() <= 64, "OUTPUT_FIELD_COUNT");
    require(!point || fields.size() == 1 && arrays == 0, "POINT_SCALAR_REQUIRED");
    require(arrays == (structure == SamplingPort.Structure.COLLECTION ? 1 : 0), "OUTPUT_COLLECTION_SHAPE");

    boolean periodic = mode.equals("PERIODIC");
    require(periodic == c.field("periodMillis").present()
        && (!c.field("repeat").present() || periodic && c.field("repeat").value() instanceof BooleanValue),
        "OUTPUT_PERIOD_CONFIG");
    require(mode.equals("ON_CHANGE") == c.field("compare").present(), "OUTPUT_COMPARE_FIELDS");
    if (mode.equals("ON_CHANGE")) {
      var keys = ((ListValue) c.field("compare").value()).values();
      require(!keys.isEmpty(), "OUTPUT_COMPARE_FIELDS");
      for (var key : keys)
        require(key instanceof TextValue field && names.remove(field.value()), "OUTPUT_COMPARE_FIELDS");
    }

    return new OutputMapping(new Identity(text(c, "ruleVersion")), new Identity(text(c, "target")),
        new Revision(text(c, "bindingRevision")), point, new Identity(text(c, "sourceNode")),
        new Identity(text(c, "sourcePort")), structure, List.copyOf(fields), mode,
        periodic ? positive(c, "periodMillis") : 0);
  }

  private static ValueType typeOf(ObjectValue spec) {
    String type = text(spec, "type");
    if (!type.equals("MEMBERS")) {
      require(!spec.field("columns").present(), "OUTPUT_SCALAR_TYPE");
      return scalar(type);
    }

    var row = new TreeMap<String, ValueType.FieldSpec>();
    for (var item : ((ListValue) spec.field("columns").value()).values()) {
      var column = (ObjectValue) item;
      var name = new Identity(text(column, "name")).value();
      var value = new ValueType.FieldSpec(scalar(text(column, "type")), true);
      require(row.put(name, value) == null, "OUTPUT_DUPLICATE_FIELD");
    }
    require(!row.isEmpty() && row.size() <= 64, "OUTPUT_COLLECTION_SHAPE");
    return new ValueType.ArrayType(new ValueType.ObjectType(row));
  }

  private static ValueType scalar(String type) {
    if (type.matches("DECIMAL:[1-9][0-9]{0,4}:(0|[1-9][0-9]{0,4})")) {
      var parts = type.split(":");
      return new ValueType.DecimalType(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
    }
    return ValueType.Primitive.valueOf(type);
  }

  /** 能力与限额只读取宿主已核权的目标修订。运行期重验摘要，禁止由节点自报放宽。 */
  ResourceSnapshot resource(Map<Identity, ResourceSnapshot> resources) {
    var binding = resources.get(target);
    require(binding != null && target.equals(binding.resourceId())
        && binding.kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
        && binding.permittedActions().contains(point ? "point.write" : "result.publish"), "OUTPUT_FORBIDDEN");

    var description = binding.description();
    require(text(description, "bindingRevision").equals(revision.value())
        && text(description, "kind").equals(point ? "POINT" : "HTTP"), "OUTPUT_BINDING_MISMATCH");
    new Identity(text(description, "objectId"));
    new Identity(text(description, "spaceId"));
    var specs = (ObjectValue) description.field("fields").value();
    require(specs.values().size() == fields.size(), "OUTPUT_TARGET_FIELDS");
    for (var field : fields)
      require(field.spec().equals(specs.values().get(field.name())), "OUTPUT_TARGET_FIELDS");

    if (structure == SamplingPort.Structure.COLLECTION) {
      require(new BooleanValue(true).equals(description.values().get("acceptsMembers")), "OUTPUT_ARRAY_UNSUPPORTED");
      positive(description, "maxMembers");
      positive(description, "maxBytes");
      long minimum = positive(description, "minIntervalMillis");
      require(period == 0 || period >= minimum, "OUTPUT_RATE_LIMIT");
    }
    return binding;
  }
}
