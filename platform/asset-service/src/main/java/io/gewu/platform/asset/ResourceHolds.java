package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.require;
import static io.gewu.platform.contracts.AssetResourceRef.Kind.*;
import static io.gewu.platform.contracts.AssetResourceRef.Source.*;

import io.gewu.platform.asset.MeteringResources.*;
import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.ResourceMapper.Hold;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetResourceRef.*;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import java.util.*;

/** 持有键由宿主分配。每个键只接受一种来源与选取，释放先到时留下终态，迟到重试不能复活。 */
final class ResourceHolds {
  private final CatalogMapper db;
  private final Grant grant;

  ResourceHolds(CatalogMapper db, Grant grant) {
    this.db = db;
    this.grant = grant;
  }

  private AssetResourceRef reference(Hold row, Kind kind) {
    return new AssetResourceRef(grant.access().space(), kind, new Identity(row.resource()), new Revision(row.version()));
  }

  private Location origin(Hold row) {
    if (row.sourceKind() == null) return null;
    var location = new Location(LocationKind.valueOf(row.sourceKind()), new Identity(row.source()));
    grant.location(location);
    return location;
  }

  private Hold checked(Use use, Kind kind) {
    grant.use(use);
    var row = db.hold(use, kind);
    if (row != null) {
      grant.resource(reference(row, kind));
      origin(row);
    }
    return row;
  }

  private void match(Hold row, AssetResourceRef ref) {
    require(reference(row, ref.kind()).equals(ref), "/ref", "RESOURCE_HOLD_CONFLICT");
    require(!row.released(), "/owner", "RESOURCE_RELEASED");
  }

  void active(Use use, AssetResourceRef ref) {
    var row = checked(use, ref.kind());
    require(row != null, "/owner", "RESOURCE_HOLD_MISSING");
    match(row, ref);
  }

  Binding calendar(Use use, AssetResourceRef ref, Source source, Use original) {
    var held = checked(use, PRODUCTION_CALENDAR);
    if (held != null) {
      match(held, ref);
      require((source == RULE_SPECIFIED) == (held.sourceKind() == null), "/calendar", "RESOURCE_HOLD_CONFLICT");
      return binding(use, ref, origin(held));
    }

    // 只有原修订、同节点、同目标、同引用和同来源方式均匹配，才保留当时的实际来源。
    var hierarchy = new CalendarInheritance(db, grant);
    Location from = null;
    if (original != null) {
      grant.use(original);
      require(original.graph().graphId().equals(use.graph().graphId()) && original.node().equals(use.node())
          && original.target().equals(use.target()), "/original", "ORIGINAL_BINDING_MISMATCH");
      var old = checked(original, PRODUCTION_CALENDAR);
      require(old != null && !old.released(), "/original", "ORIGINAL_BINDING_MISSING");
      if (source == ASSET_INHERITED && reference(old, PRODUCTION_CALENDAR).equals(ref))
        from = origin(old);
    }
    if (source == ASSET_INHERITED && from == null) {
      var resolved = hierarchy.nearest(use.target());
      require(resolved.ref().equals(ref), "/calendar", "CALENDAR_SOURCE_MISMATCH");
      from = resolved.source();
    } else {
      hierarchy.checkTarget(use.target());
    }

    db.insertHold(use, ref, from == null ? null : from.kind().name(),
        from == null ? null : from.id().value(), null, false);
    return binding(use, ref, from);
  }

  private Binding binding(Use use, AssetResourceRef ref, Location from) {
    return from == null
        ? new Binding(ref, RULE_SPECIFIED, new Identity(use.graph().graphId()))
        : new Binding(ref, ASSET_INHERITED, from.id());
  }

  void scope(Use use, AssetResourceRef ref, String selection) {
    var held = checked(use, METERING_SCOPE);
    if (held != null) {
      match(held, ref);
      require(selection.equals(held.selection()), "/selected", "RESOURCE_HOLD_CONFLICT");
      return;
    }

    new CalendarInheritance(db, grant).checkTarget(use.target());
    db.insertHold(use, ref, null, null, selection, false);
  }

  void release(Use use, AssetResourceRef ref) {
    var held = checked(use, ref.kind());
    if (held == null) {
      db.insertHold(use, ref, null, null, null, true);
    } else {
      require(reference(held, ref.kind()).equals(ref), "/ref", "RESOURCE_HOLD_CONFLICT");
      if (!held.released()) db.releaseHold(use, ref.kind());
    }
  }

  /** 先在服务内按主键翻页，再按本次授权过滤。受限位置和原始行号不进入影响提示。 */
  List<Use> impacts(AssetResourceRef ref) {
    var result = new ArrayList<Use>();
    long after = 0;
    while (true) {
      var page = db.impacts(ref, after);
      for (var row : page) {
        var graph = new GraphRef(ref.spaceId().value(), row.graph(), row.revision());
        var target = new Location(LocationKind.valueOf(row.locationKind()), new Identity(row.location()));
        var use = new Use(graph, new Identity(row.node()), target, new Identity(row.owner()));
        if (grant.allows(use) && (row.sourceKind() == null || grant.locations().contains(
            new Location(LocationKind.valueOf(row.sourceKind()), new Identity(row.source()))))) result.add(use);
        after = row.id();
      }
      if (page.size() < 100) return List.copyOf(result);
    }
  }
}
