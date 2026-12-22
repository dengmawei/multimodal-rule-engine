package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.lang.reflect.*;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;

/**
 * Internal adapter for explicitly allowlisted platform DTOs; never arbitrary plugin
 * deserialization.
 */
final class RecordWire {
  private RecordWire() {}

  // 测点契约的传输对象均为闭集必填字段。授权范围只由宿主传入，不接受反序列化。
  private static final Set<Class<?>> POINT_RECORDS = Set.of(
      SourceCatalog.Source.class, SourceCatalog.DeviceKey.class, SourceCatalog.Entry.class, SourceCatalog.Page.class,
      SamplingEvent.class, SamplingEvent.Rule.class, SamplingEvent.Report.class,
      SourceCatalog.Offset.class, SourceCatalog.RawRecord.class,
      DataStreamContract.class, DataStreamContract.JsonLayout.class,
      DataStreamContract.StreamRef.class, DataStreamContract.PointField.class,
      DataStreamContract.RecordPosition.class, DataStreamContract.Reading.class,
      MultiRoleSnapshot.class, MultiRoleSnapshot.Content.class, MultiRoleSnapshot.Member.class,
      MultiRoleSnapshot.RoleBinding.class, MultiRoleSnapshot.Attribute.class, MultiRoleSnapshot.AttributeSpec.class,
      AssetBindingSnapshot.class, AssetBindingSnapshot.SnapshotRef.class,
      AssetBindingSnapshot.TemplatePoint.class, AssetBindingSnapshot.Binding.class);

  private static final Set<Class<?>> RECORDS = Set.of(
            SamplingReceipt.class,
            Manifest.class,
            Manifest.Compatibility.class,
            Manifest.Backend.class,
            Manifest.Codec.class,
            Manifest.AsyncOperation.class,
            OperationRef.class, CodecRef.class,
            Manifest.Frontend.class,
            RequestIdentity.class,
            PackageReference.class,
            PreviewContext.class,
            Diagnostic.class,
            Diagnostic.Location.class,
            InstallContracts.UploadRequest.class,
            InstallContracts.UploadAccepted.class,
            InstallContracts.OperationQuery.class,
            InstallContracts.CheckResult.class,
            InstallContracts.InstallReport.class,
            InstallContracts.OperationSnapshot.class,
            EventRecord.class, OutputRecord.class, Quality.class,
            PlanningWire.Request.class, PlanningWire.Response.class, ResolveContext.class, ResolveContext.Binding.class, ResourceSnapshot.class,
            PackagePlanningWire.Context.class, PackagePlanningWire.Node.class, PackagePlanningWire.Request.class,
            PackagePlanningWire.Basis.class, PackagePlanningWire.Definition.class, PackagePlanningWire.Response.class,
            InputContracts.class, InputContracts.Binding.class, PortShape.class, PortContract.class,
            PortContract.Cardinality.class, PortContract.EventRequirement.class, PortContract.FieldRequirement.class,
            EventContract.class, EventContract.Field.class, EventContract.KeySemantics.class,
            EventContract.TimeSemantics.class, EventContract.ChangeSemantics.class,
            ValueType.DecimalType.class, ValueType.ObjectType.class, ValueType.ArrayType.class,
            ValueType.NullableType.class, ValueType.FieldSpec.class,
            ResolvedNodeJson.StageExchangeNode.class,
            ResolvedNode.class, ConfigView.class, NodeRequirements.class, NodeRequirements.Partition.class,
            NodeRequirements.Time.class, StateDescriptor.class, StateDescriptor.CleanupPolicy.class,
            StateDescriptor.ResourceLimit.class,
            PublicValue.BooleanValue.class, PublicValue.TextValue.class, PublicValue.Int32Value.class,
            PublicValue.Int64Value.class, PublicValue.DecimalValue.class, PublicValue.Float64Value.class,
            PublicValue.TimestampValue.class, PublicValue.ObjectValue.class, PublicValue.ListValue.class);

  static boolean known(Class<?> c) {
    return RECORDS.contains(c) || POINT_RECORDS.contains(c);
  }

  static Object write(Object value) {
    return write(value, false);
  }

  static Object writeStable(Object value) {
    return orderedJson(write(value, true));
  }

  static Object orderedJson(Object encoded) {
    // 编码后的标签和值对象也可能来自 Map.of，其顺序在不同 JVM 中未定义。
    if (encoded instanceof Map<?, ?> map) {
      var ordered = new TreeMap<String, Object>();
      map.forEach((key, value) -> ordered.put((String)key, orderedJson(value)));
      return ordered;
    }
    if (encoded instanceof List<?> list) return list.stream().map(RecordWire::orderedJson).toList();
    return encoded;
  }

  private static Object write(Object value, boolean stableSets) {
    if (value instanceof ValueType type) return PlanningValues.type(type);
    if (value instanceof PublicValue publicValue) return PlanningValues.value(publicValue);
    return writePlain(value, stableSets);
  }

  static Object writePlain(Object value) {
    return writePlain(value, false);
  }

  private static Object writePlain(Object value, boolean stableSets) {
    if (value == null
        || value instanceof String
        || value instanceof Boolean
        || value instanceof Integer) return value;
    if (value instanceof Long l) return Long.toString(l);
    if (value instanceof Duration duration) return duration.toString();
    if (value instanceof BigDecimal || value instanceof Double) return value.toString();
    if (value instanceof Enum<?> e) return e.name();
    if (value instanceof Identity x) return x.value();
    if (value instanceof Revision x) return x.value();
    if (value instanceof PackageDigest x) return x.value();
    if (value instanceof PackagePath x) return x.value();
    if (value instanceof RecordChange.Append) return "APPEND";
    if (value instanceof RecordChange.Upsert change)
      return Map.of("mode", "UPSERT", "resultKey", change.resultKey().value(), "revision", change.revision().value());
    if (value instanceof Instant x)
      return Map.of(
          "epochSeconds", Long.toString(x.getEpochSecond()), "nanoAdjustment", x.getNano());
    if (value instanceof Collection<?> x) {
      List<Object> r = new ArrayList<>();
      for (Object e : x) r.add(write(e, stableSets));
      if (stableSets && x instanceof Set<?>) r.sort(Comparator.comparing(item -> JsonSupport.write(orderedJson(item))));
      return r;
    }
    if (value instanceof Map<?, ?> x) {
      Map<String, Object> r = new TreeMap<>();
      x.forEach(
          (k, v) -> {
            if (k instanceof Identity id) r.put(id.value(),write(v, stableSets));
            else if (k instanceof String key) r.put(key,write(v, stableSets));
            else throw new WireException("", "invalid map key");
          });
      return r;
    }
    if (!known(value.getClass())) throw new WireException("", "unsupported DTO type");
    Map<String, Object> result = new LinkedHashMap<>();
    for (var c : value.getClass().getRecordComponents())
      try {
        Object field = c.getAccessor().invoke(value);
        // 旧读取器拒绝未知声明。无扩展的包继续使用原有 manifest 字节形状。
        if (value instanceof Manifest.Backend && field instanceof List<?> list && list.isEmpty())
          continue;
        if (value instanceof ResolvedNode && c.getName().equals("codecs") && ((List<?>)field).isEmpty())
          continue;
        if (field != null || c.getName().equals("persistedGraphRevision"))
          result.put(c.getName(), write(field, stableSets));
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    return result;
  }

  static Object read(JsonNode n, Type type, String p) {
    if (n == null) {
      if (type instanceof Class<?> c && c.isPrimitive())
        throw new WireException(p, "required primitive missing/null");
      return null;
    }
    if (n.isNull()) throw new WireException(p, "explicit null is not permitted here");
    try {
      if (type instanceof ParameterizedType pt) {
        Class<?> raw = (Class<?>) pt.getRawType();
        Type[] args = pt.getActualTypeArguments();
        if (raw == List.class || raw == Set.class) {
          if (!n.isArray()) throw new WireException(p, "array required");
          List<Object> result = new ArrayList<>();
          for (int i = 0; i < n.size(); i++) result.add(read(n.get(i), args[0], p + "/" + i));
          if (raw == Set.class) {
            Set<Object> set = new LinkedHashSet<>(result);
            if (set.size() != result.size()) throw new WireException(p, "duplicate set entry");
            return set;
          }
          return result;
        }
        if (raw == Map.class && (args[0] == String.class || args[0] == Identity.class)) {
          if (!n.isObject()) throw new WireException(p, "object required");
          Map<Object, Object> result = new LinkedHashMap<>();
          n.properties()
              .forEach(
                  e ->
                      result.put(
                          args[0] == Identity.class ? new Identity(e.getKey()) : e.getKey(),
                          read(e.getValue(), args[1], JsonSupport.child(p, e.getKey()))));
          return result;
        }
        throw new WireException(p, "unsupported generic type");
      }
      Class<?> c = (Class<?>) type;
      if (c == ValueType.class) return PlanningValues.readType(n,p);
      if (c == RecordChange.class) {
        if (n.isTextual() && JsonSupport.string(n,p).equals("APPEND")) return new RecordChange.Append();
        if (n.isObject()) {
          var fields = Set.of("mode", "resultKey", "revision");
          JsonSupport.fields(n, p, fields, fields);
          if ("UPSERT".equals(JsonSupport.string(n.get("mode"), p + "/mode"))) {
            return new RecordChange.Upsert(new Identity(JsonSupport.string(n.get("resultKey"), p + "/resultKey")),
                new Revision(JsonSupport.string(n.get("revision"), p + "/revision")));
          }
        }
        throw new WireException(p,"unsupported record change");
      }
      if (c == PublicValue.class || c == PublicValue.ObjectValue.class || c == PublicValue.TimestampValue.class)
        return c.cast(PlanningValues.readValue(n,p));
      return readPlain(n,c,p);
    } catch (WireException e) {
      throw e;
    } catch (IllegalArgumentException | NullPointerException | ClassCastException e) {
      throw new WireException(p, "invalid declared field value");
    }
  }

  static Object readPlain(JsonNode n, Class<?> c, String p) {
    try {
      if (c == String.class) return JsonSupport.string(n, p);
      if (c == int.class || c == Integer.class) return JsonSupport.integer(n, p);
      if (c == boolean.class || c == Boolean.class) {
        if (!n.isBoolean()) throw new WireException(p, "boolean required");
        return n.booleanValue();
      }
      if (c == Long.class || c == long.class) {
        String s = JsonSupport.string(n, p);
        if (!s.matches("0|-?[1-9][0-9]*"))
          throw new WireException(p, "canonical int64 string required");
        return Long.valueOf(s);
      }
      if (c == Identity.class) return new Identity(JsonSupport.string(n, p));
      if (c == Revision.class) return new Revision(JsonSupport.string(n, p));
      if (c == PackageDigest.class) return new PackageDigest(JsonSupport.string(n, p));
      if (c == PackagePath.class) return new PackagePath(JsonSupport.string(n, p));
      if (c == Duration.class) return Duration.parse(JsonSupport.string(n,p));
      if (c == BigDecimal.class) return new BigDecimal(JsonSupport.string(n,p));
      if (c == double.class) return Double.parseDouble(JsonSupport.string(n,p));
      if (c == Instant.class) {
        JsonSupport.fields(
            n,
            p,
            Set.of("epochSeconds", "nanoAdjustment"),
            Set.of("epochSeconds", "nanoAdjustment"));
        return new PublicValue.TimestampValue(
                (Long) read(n.get("epochSeconds"), Long.class, p + "/epochSeconds"),
                JsonSupport.integer(n.get("nanoAdjustment"), p + "/nanoAdjustment"))
            .instant();
      }
      if (c.isEnum()) {
        if (!Set.of("io.gewu.platform.contracts","io.gewu.platform.sdk","io.gewu.platform.json").contains(c.getPackageName()))
          throw new WireException(p, "unsupported enum");
        String s = JsonSupport.string(n, p);
        for (Object e : c.getEnumConstants()) if (((Enum<?>) e).name().equals(s)) return e;
        throw new WireException(p, "unknown enum value");
      }
      if (!known(c)) throw new WireException(p, "unsupported DTO type");
      RecordComponent[] fields = c.getRecordComponents();
      Set<String> allowed = new HashSet<>();
      for (var f : fields) allowed.add(f.getName());
      // v1 正文及快照摘要保持原样。布局与点码路径的必需条件由声明构造器按版本和点数核对。
      Set<String> required = POINT_RECORDS.contains(c) ? allowed : Set.of();
      if (c == DataStreamContract.class) required = Set.of("formatVersion", "ref", "fields");
      if (c == DataStreamContract.JsonLayout.class)
        required = Set.of("devicePointer", "timestampPointer", "valuePointers");
      JsonSupport.fields(n, p, allowed, required);
      Object[] values = new Object[fields.length];
      Class<?>[] types = new Class<?>[fields.length];
      for (int i = 0; i < fields.length; i++) {
        if (c == PreviewContext.class && fields[i].getName().equals("persistedGraphRevision")) {
          JsonNode graphRevision = n.get("persistedGraphRevision");
          if (graphRevision == null || !graphRevision.isNull()) {
            throw new WireException(
                JsonSupport.child(p, "persistedGraphRevision"), "preview requires explicit null");
          }
          values[i] = null;
          types[i] = fields[i].getType();
          continue;
        }
        values[i] =
            read(
                n.get(fields[i].getName()),
                fields[i].getGenericType(),
                JsonSupport.child(p, fields[i].getName()));
        types[i] = fields[i].getType();
      }
      return c.getConstructor(types).newInstance(values);
    } catch (WireException e) {
      throw e;
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof PointContractException failure) {
        throw new WireException(p + failure.pointer(), failure.code(), "point contract invariant violated");
      }
      throw new WireException(p, "descriptor invariant violated");
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    } catch (IllegalArgumentException | NullPointerException e) {
      throw new WireException(p, "invalid declared field value");
    }
  }
}
