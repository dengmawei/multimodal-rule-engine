package io.gewu.platform.contracts;

import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import java.util.*;

/** 资产方冻结完整成员、静态属性和每个部件角色的来源。业务点换绑不改变其身份。 */
public record MultiRoleSnapshot(int formatVersion, SnapshotRef ref, Content content)
    implements BindingSnapshot {

  public MultiRoleSnapshot {
    if (formatVersion != 2) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
    Checks.required(ref, "ref");
    Checks.required(content, "content");
    for (var stream : content.streams()) {
      if (!ref.spaceId().equals(stream.ref().spaceId()))
        throw new PointContractException("/content/streams", "SPACE_MISMATCH");
    }
  }

  public record BusinessPointKey(Identity spaceId, Identity assetId, Identity businessPointId) {
    public BusinessPointKey {
      Checks.required(spaceId, "spaceId");
      Checks.required(assetId, "assetId");
      Checks.required(businessPointId, "businessPointId");
    }
  }

  public record AttributeSpec(ValueType type, String unit) {
    public AttributeSpec {
      if (!(type instanceof ValueType.Primitive))
        throw new PointContractException("/type", "UNSUPPORTED_ATTRIBUTE_TYPE");
      Checks.text(unit, "unit");
    }

    private void validate(Attribute attribute, String path) {
      if (!unit.equals(attribute.unit())) throw new PointContractException(path + "/unit", "UNIT_MISMATCH");
      var value = attribute.value();
      boolean matches = switch ((ValueType.Primitive) type) {
        case FLOAT64 -> value instanceof PublicValue.Float64Value;
        case INT32 -> value instanceof PublicValue.Int32Value;
        case INT64 -> value instanceof PublicValue.Int64Value;
        case STRING -> value instanceof PublicValue.TextValue;
        case BOOLEAN -> value instanceof PublicValue.BooleanValue;
        case TIMESTAMP -> value instanceof PublicValue.TimestampValue;
        case BYTES -> value instanceof PublicValue.BytesValue;
      };
      if (!matches) throw new PointContractException(path + "/value", "TYPE_MISMATCH");
    }
  }

  public record Attribute(PublicValue value, String unit) {
    public Attribute {
      Checks.required(value, "value");
      Checks.text(unit, "unit");
    }
  }

  public record Member(Identity memberRole, Map<Identity, Attribute> attributes) {
    public Member {
      Checks.required(memberRole, "memberRole");
      attributes = Map.copyOf(attributes);
    }
  }

  public record RoleBinding(StreamRef stream, Binding point) {
    public RoleBinding {
      Checks.required(stream, "stream");
      Checks.required(point, "point");
    }

    public PointKey key(TemplatePoint template) {
      return new PointKey(new DeviceKey(Source.of(stream), point.deviceId()), template.pointCode());
    }
  }

  /** 成员清单独立于绑定。每名成员都必须覆盖声明的全部角色和属性，禁止从成功绑定反推成员。 */
  public record Content(
      Set<DataStreamContract> streams,
      Map<Identity, TemplatePoint> componentRoles,
      Map<Identity, AttributeSpec> attributeSpecs,
      Map<Identity, Member> members,
      Map<Identity, Map<Identity, RoleBinding>> bindings) {
    public Content {
      streams = Set.copyOf(streams);
      componentRoles = Map.copyOf(componentRoles);
      attributeSpecs = Map.copyOf(attributeSpecs);
      members = Map.copyOf(members);
      var copy = new HashMap<Identity, Map<Identity, RoleBinding>>();
      bindings.forEach((id, points) -> copy.put(id, Map.copyOf(points)));
      bindings = Map.copyOf(copy);

      if (members.isEmpty()) throw new PointContractException("/members", "INVALID_MEMBERS");
      if (componentRoles.isEmpty()) throw new PointContractException("/componentRoles", "ROLES_REQUIRED");
      var templates = new HashSet<Identity>();
      for (var template : componentRoles.values()) {
        if (!templates.add(template.templatePointId()))
          throw new PointContractException("/componentRoles", "DUPLICATE_TEMPLATE_POINT");
      }

      var declarations = new HashMap<StreamRef, DataStreamContract>();
      for (var stream : streams) {
        if (declarations.put(stream.ref(), stream) != null)
          throw new PointContractException("/streams", "DUPLICATE_STREAM");
      }

      var used = new HashSet<StreamRef>();
      var sources = new HashSet<PointKey>();
      var acquisitions = new HashSet<Identity>();
      var business = new HashSet<Identity>();
      for (var asset : members.keySet()) {
        var attributes = members.get(asset).attributes();
        String path = "/members/" + asset.value() + "/attributes";
        for (var id : attributeSpecs.keySet()) {
          var attribute = attributes.get(id);
          if (attribute == null) throw new PointContractException(path + "/" + id.value(), "ATTRIBUTE_MISSING");
          attributeSpecs.get(id).validate(attribute, path + "/" + id.value());
        }
        if (attributes.size() != attributeSpecs.size())
          throw new PointContractException(path, "UNEXPECTED_ATTRIBUTE");

        var points = bindings.get(asset);
        path = "/bindings/" + asset.value();
        if (points == null) throw new PointContractException(path, "BINDING_MISSING");
        for (var role : componentRoles.keySet()) {
          String location = path + "/" + role.value();
          var binding = points.get(role);
          if (binding == null) throw new PointContractException(location, "BINDING_MISSING");
          var template = componentRoles.get(role);
          validateField(declarations.get(binding.stream()), template, binding.point(), location);
          used.add(binding.stream());

          // 同一设备的不同字段可以分担多个角色，单个采集点或业务点不得重复占位。
          if (!sources.add(binding.key(template))
              || !acquisitions.add(binding.point().acquisitionPointId())
              || !business.add(binding.point().businessPointId()))
            throw new PointContractException(location, "DUPLICATE_BINDING");
        }
        if (points.size() != componentRoles.size())
          throw new PointContractException(path, "UNEXPECTED_BINDING");
      }
      if (bindings.size() != members.size())
        throw new PointContractException("/bindings", "UNEXPECTED_BINDING");
      if (used.size() != streams.size())
        throw new PointContractException("/streams", "UNUSED_STREAM");
    }

    private static void validateField(
        DataStreamContract stream, TemplatePoint template, Binding point, String path) {
      if (stream == null) throw new PointContractException(path + "/stream", "STREAM_MISMATCH");
      var field = stream.fields().stream().filter(f -> f.fieldPath().equals(point.fieldPath()))
          .findFirst().orElseThrow(() -> new PointContractException(path + "/point/fieldPath", "UNKNOWN_FIELD"));
      if (!field.pointCode().equals(template.pointCode()))
        throw new PointContractException(path + "/point/fieldPath", "FIELD_MISMATCH");
      if (!field.type().equals(template.type()))
        throw new PointContractException(path, "TYPE_MISMATCH");
      if (!field.unit().equals(template.unit()))
        throw new PointContractException(path, "UNIT_MISMATCH");
    }
  }

  public record Target(BusinessPointKey businessPoint, Identity memberRole, Identity componentRole,
                       Identity templatePointId, RoleBinding binding) {}

  public record BusinessReading(Reading reading, Target target, SnapshotRef snapshotRef) {}

  /** 每份已校验快照构建一次索引。运行时不查管理库，未选中的合法字段不参与配对。 */
  public final class Resolver {
    private final Map<StreamRef, DataStreamContract> declarations = new HashMap<>();
    private final Map<PointKey, Target> targets = new HashMap<>();

    private Resolver() {
      content.streams().forEach(stream -> declarations.put(stream.ref(), stream));
      content.bindings().forEach((asset, roles) -> roles.forEach((role, binding) -> {
        var template = content.componentRoles().get(role);
        var key = new BusinessPointKey(ref.spaceId(), asset, binding.point().businessPointId());
        targets.put(binding.key(template), new Target(key, content.members().get(asset).memberRole(),
            role, template.templatePointId(), binding));
      }));
    }

    public Optional<BusinessReading> resolve(Reading reading) {
      var stream = declarations.get(reading.source().stream());
      if (stream == null) throw new PointContractException("/source/stream", "STREAM_MISMATCH");
      stream.requireReading(reading);

      var target = targets.get(PointKey.of(reading));
      if (target == null) return Optional.empty();
      if (!target.binding().stream().equals(stream.ref()))
        throw new PointContractException("/source/stream", "STREAM_MISMATCH");
      return Optional.of(new BusinessReading(reading, target, ref));
    }
  }

  public Resolver resolver() {
    return new Resolver();
  }
}
