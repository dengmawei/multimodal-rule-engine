package io.gewu.platform.contracts;

import java.util.Set;

/** 资产目录发布的精确版本。资源身份按空间和类型隔离，引用本身不授予读写权限。 */
public record AssetResourceRef(Identity spaceId, Kind kind, Identity resourceId, Revision version) {
  public enum Kind { METERING_SCOPE, PRODUCTION_CALENDAR }
  public enum Source { ASSET_INHERITED, RULE_SPECIFIED }

  public AssetResourceRef {
    Checks.required(spaceId, "spaceId");
    Checks.required(kind, "kind");
    Checks.required(resourceId, "resourceId");
    Checks.required(version, "version");
  }

  void requireKind(Kind expected) {
    if (kind != expected) throw new PointContractException("/ref/kind", "RESOURCE_KIND_MISMATCH");
  }

  /** sourceId 指向实际提供默认值的资产或显式指定版本的规则。发布新版不改变已有绑定。 */
  public record Binding(AssetResourceRef ref, Source source, Identity sourceId) {
    public Binding {
      Checks.required(ref, "ref");
      Checks.required(source, "source");
      Checks.required(sourceId, "sourceId");
    }
  }

  /** 由宿主按本次读取授权提供，不能从资源正文恢复。缺版不得回退到最新版本。 */
  public record ReadScope(Identity spaceId, Set<AssetResourceRef> readable) {
    public ReadScope {
      Checks.required(spaceId, "spaceId");
      readable = Set.copyOf(readable);
    }

    public void requireReadable(AssetResourceRef expected) {
      if (!spaceId.equals(expected.spaceId()))
        throw new PointContractException("/ref/spaceId", "SPACE_MISMATCH");
      if (!readable.contains(expected))
        throw new PointContractException("/ref", "SCOPE_DENIED");
    }

    public void require(AssetResourceRef expected, AssetResourceRef actual) {
      requireReadable(expected);
      if (actual == null) {
        String code = expected.kind() == Kind.PRODUCTION_CALENDAR
            ? "CALENDAR_VERSION_MISSING" : "METERING_VERSION_MISSING";
        throw new PointContractException("/ref/version", code);
      }
      if (!spaceId.equals(actual.spaceId()))
        throw new PointContractException("/ref/spaceId", "SPACE_MISMATCH");
      if (!expected.equals(actual))
        throw new PointContractException("/ref", "RESOURCE_VERSION_MISMATCH");
    }
  }
}
