package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 资产方写入已校验的快照。消费方须同时持有冻结引用及当前读取授权。 */
public final class AssetBindingSnapshotJsonCodec {
  /** 生产方从同一份不可变清单生成引用和正文，空间沿用已授权的来源声明。 */
  public AssetBindingSnapshot freeze(
      Identity groupId,
      Revision revision,
      DataStreamContract stream,
      TemplatePoint template,
      List<Identity> members,
      Map<Identity, Binding> bindings) {
    members = List.copyOf(members);
    bindings = Map.copyOf(bindings);
    var ref = reference(groupId, revision, stream, template, members, bindings);
    return new AssetBindingSnapshot(1, ref, stream, template, members, bindings);
  }

  public String write(AssetBindingSnapshot snapshot) {
    requireDigest(snapshot);
    return JsonSupport.write(RecordWire.writeStable(snapshot));
  }

  public MultiRoleSnapshot freezeRoles(
      Identity spaceId, Identity groupId, Revision revision, MultiRoleSnapshot.Content content) {
    return new MultiRoleSnapshot(2, roleReference(spaceId, groupId, revision, content), content);
  }

  public String writeRoles(MultiRoleSnapshot snapshot) {
    requireRoleDigest(snapshot);
    return JsonSupport.write(RecordWire.writeStable(snapshot));
  }

  public AssetBindingSnapshot read(String json, SnapshotRef expected, ReadScope scope) {
    return (AssetBindingSnapshot) decode(json, expected, scope, true);
  }

  public BindingSnapshot readAny(String json, SnapshotRef expected, ReadScope scope) {
    return decode(json, expected, scope, false);
  }

  /** 先核对精确引用与正文内的所有空间，再解码成员，避免通过错误路径泄露越权的资产。 */
  private BindingSnapshot decode(String json, SnapshotRef expected, ReadScope scope, boolean legacyOnly) {
    if (scope == null || expected == null || !scope.permits(expected)) throw denied();

    // 核对实际归属后才允许产生包含成员路径的诊断。
    var root = JsonSupport.parse(json);
    var actual = (SnapshotRef) RecordWire.read(root.get("ref"), SnapshotRef.class, "/ref");
    if (actual == null) throw new WireException("/ref", "snapshot reference required");
    if (!scope.permits(actual)) throw denied();
    int version = JsonSupport.integer(root.get("formatVersion"), "/formatVersion");
    if (version == 1) {
      requireSpace(root.at("/stream/ref"), scope);
    } else if (version == 2 && !legacyOnly) {
      for (var stream : root.at("/content/streams")) requireSpace(stream.path("ref"), scope);
      for (var roles : root.at("/content/bindings"))
        for (var binding : roles) requireSpace(binding.path("stream"), scope);
    } else throw unsupported();

    if (!expected.equals(actual))
      throw new WireException("/ref", "SNAPSHOT_MISMATCH", "requested snapshot revision required");

    if (version == 2) {
      var snapshot = (MultiRoleSnapshot) RecordWire.read(root, MultiRoleSnapshot.class, "");
      requireRoleDigest(snapshot);
      return snapshot;
    }

    var snapshot = (AssetBindingSnapshot) RecordWire.read(root, AssetBindingSnapshot.class, "");
    requireDigest(snapshot);
    return snapshot;
  }

  private static void requireSpace(JsonNode ref, ReadScope scope) {
    if (!scope.spaceId().value().equals(ref.path("spaceId").stringValue())) throw denied();
  }

  private static WireException unsupported() {
    return new WireException("/formatVersion", "UNSUPPORTED_VERSION", "unsupported snapshot version");
  }

  private static SnapshotRef roleReference(
      Identity spaceId, Identity groupId, Revision revision, MultiRoleSnapshot.Content content) {
    var digest = PlanningFingerprint.of("asset-binding-snapshot-v2",
        List.of(2, spaceId, groupId, revision, content));
    return new SnapshotRef(spaceId, groupId, revision, digest);
  }

  private static void requireRoleDigest(MultiRoleSnapshot snapshot) {
    var ref = snapshot.ref();
    if (!ref.equals(roleReference(ref.spaceId(), ref.groupId(), ref.revision(), snapshot.content())))
      throw new WireException("/ref/contentDigest", "SNAPSHOT_MISMATCH", "snapshot content changed");
  }

  private static SnapshotRef reference(
      Identity groupId,
      Revision revision,
      DataStreamContract stream,
      TemplatePoint template,
      List<Identity> members,
      Map<Identity, Binding> bindings) {
    var spaceId = stream.ref().spaceId();
    var digest = PlanningFingerprint.of("asset-binding-snapshot-v1",
        List.of(1, spaceId, groupId, revision, stream, template, members, bindings));
    return new SnapshotRef(spaceId, groupId, revision, digest);
  }

  /** 先报具体的缺绑和字段冲突，再识别同一修订下同时改写成员和绑定的情况。 */
  private static void requireDigest(AssetBindingSnapshot snapshot) {
    var ref = snapshot.ref();
    var computed = reference(ref.groupId(), ref.revision(), snapshot.stream(), snapshot.template(),
        snapshot.members(), snapshot.bindings());
    if (!computed.equals(ref))
      throw new WireException("/ref/contentDigest", "SNAPSHOT_MISMATCH", "snapshot content changed");
  }

  private static WireException denied() {
    return new WireException("", "SCOPE_DENIED", "snapshot access denied");
  }
}
