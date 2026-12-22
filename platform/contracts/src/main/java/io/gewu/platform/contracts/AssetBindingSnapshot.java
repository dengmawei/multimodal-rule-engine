package io.gewu.platform.contracts;

import io.gewu.platform.contracts.DataStreamContract.Reading;
import java.util.*;

/** 资产方按机组冻结一次规则选点。成员由资产清单给出，不能从成功绑定的设备反推分母。 */
public record AssetBindingSnapshot(
    int formatVersion,
    SnapshotRef ref,
    DataStreamContract stream,
    TemplatePoint template,
    List<Identity> members,
    Map<Identity, Binding> bindings) implements BindingSnapshot {

  public AssetBindingSnapshot {
    if (formatVersion != 1) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
    Checks.required(ref, "ref");
    Checks.required(stream, "stream");
    Checks.required(template, "template");
    if (!ref.spaceId().equals(stream.ref().spaceId()))
      throw new PointContractException("/stream/ref/spaceId", "SPACE_MISMATCH");

    members = List.copyOf(members);
    bindings = Map.copyOf(bindings);
    if (members.isEmpty() || new HashSet<>(members).size() != members.size())
      throw new PointContractException("/members", "INVALID_MEMBERS");

    var field = stream.fields().stream().filter(f -> f.pointCode().equals(template.pointCode()))
        .findFirst().orElseThrow(() -> new PointContractException("/template/pointCode", "UNKNOWN_POINT"));
    if (!field.type().equals(template.type()))
      throw new PointContractException("/template/type", "TYPE_MISMATCH");
    if (!field.unit().equals(template.unit()))
      throw new PointContractException("/template/unit", "UNIT_MISMATCH");

    // 一个模板测点下，每台泵须有独立的采集来源和业务点，防止一条读数同时充当两名成员。
    var devices = new HashSet<Identity>();
    var acquisitions = new HashSet<Identity>();
    var businessPoints = new HashSet<Identity>();
    for (var asset : members) {
      var path = "/bindings/" + asset.value();
      var binding = bindings.get(asset);
      if (binding == null) throw new PointContractException(path, "BINDING_MISSING");
      if (!field.fieldPath().equals(binding.fieldPath()))
        throw new PointContractException(path + "/fieldPath", "FIELD_MISMATCH");
      if (!devices.add(binding.deviceId()))
        throw new PointContractException(path + "/deviceId", "DUPLICATE_BINDING");
      if (!acquisitions.add(binding.acquisitionPointId()))
        throw new PointContractException(path + "/acquisitionPointId", "DUPLICATE_BINDING");
      if (!businessPoints.add(binding.businessPointId()))
        throw new PointContractException(path + "/businessPointId", "DUPLICATE_BINDING");
    }
    if (bindings.size() != members.size())
      throw new PointContractException("/bindings", "UNEXPECTED_BINDING");
  }

  public record SnapshotRef(
      Identity spaceId, Identity groupId, Revision revision, PackageDigest contentDigest) {
    public SnapshotRef {
      Checks.required(spaceId, "spaceId");
      Checks.required(groupId, "groupId");
      Checks.required(revision, "revision");
      Checks.required(contentDigest, "contentDigest");
    }
  }

  /** 由宿主按当前授权构造，调用方提交的快照引用不授予读取权限。 */
  public record ReadScope(Identity spaceId, Set<Identity> groupIds) {
    public ReadScope {
      Checks.required(spaceId, "spaceId");
      groupIds = Set.copyOf(groupIds);
    }

    public boolean permits(SnapshotRef ref) {
      return spaceId.equals(ref.spaceId()) && groupIds.contains(ref.groupId());
    }
  }

  public record TemplatePoint(
      Identity templatePointId, Identity pointCode, ValueType type, String unit) {
    public TemplatePoint {
      Checks.required(templatePointId, "templatePointId");
      Checks.required(pointCode, "pointCode");
      Checks.required(type, "type");
      Checks.text(unit, "unit");
    }
  }

  /** 以资产实例 ID 为键。采集点标识设备字段，业务点标识资产上的模板测点实例。 */
  public record Binding(
      Identity acquisitionPointId,
      Identity deviceId,
      String fieldPath,
      Identity businessPointId,
      Revision bindingRevision) {
    public Binding {
      Checks.required(acquisitionPointId, "acquisitionPointId");
      Checks.required(deviceId, "deviceId");
      Checks.text(fieldPath, "fieldPath");
      Checks.required(businessPointId, "businessPointId");
      Checks.required(bindingRevision, "bindingRevision");
    }
  }

  public record BusinessReading(
      Reading reading,
      Binding binding,
      Identity assetId,
      Identity templatePointId,
      SnapshotRef snapshotRef) {}

  public record ScopeDiff(Set<Identity> added, Set<Identity> removed) {
    public ScopeDiff {
      added = Set.copyOf(added);
      removed = Set.copyOf(removed);
    }
  }

  /** 只跳过已声明但本规则未选中的点码。选中字段缺少绑定必须显式报错。 */
  public Optional<BusinessReading> resolve(Reading reading) {
    stream.requireReading(reading);
    if (!template.pointCode().equals(reading.field().pointCode())) return Optional.empty();

    for (var entry : bindings.entrySet()) {
      if (entry.getValue().deviceId().equals(reading.deviceId())) {
        return Optional.of(new BusinessReading(reading, entry.getValue(), entry.getKey(),
            template.templatePointId(), ref));
      }
    }
    throw new PointContractException("/deviceId", "BINDING_MISSING");
  }

  public ScopeDiff diff(AssetBindingSnapshot other) {
    if (!ref.spaceId().equals(other.ref.spaceId()) || !ref.groupId().equals(other.ref.groupId()))
      throw new PointContractException("/ref", "SCOPE_MISMATCH");

    var added = new HashSet<>(other.members);
    added.removeAll(bindings.keySet());
    var removed = new HashSet<>(members);
    removed.removeAll(other.bindings.keySet());
    return new ScopeDiff(added, removed);
  }
}
