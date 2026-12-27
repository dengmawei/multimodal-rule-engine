package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.require;
import static io.gewu.platform.asset.MeteringResources.LocationKind.*;
import static io.gewu.platform.contracts.AssetResourceRef.Kind.PRODUCTION_CALENDAR;

import io.gewu.platform.asset.AssetGraph.Relation;
import io.gewu.platform.asset.MeteringResources.*;
import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.ResourceMapper.DefaultRow;
import io.gewu.platform.contracts.*;
import java.util.*;

/** 实例沿部件、所属组和组树逐层向上。生产关联没有父子语义。不可见来源不能被忽略后改取远端。 */
final class CalendarInheritance {
  private final CatalogMapper db;
  private final Grant grant;
  private final String space;

  CalendarInheritance(CatalogMapper db, Grant grant) {
    this.db = db;
    this.grant = grant;
    space = grant.access().space().value();
  }

  void checkTarget(Location target) {
    grant.location(target);
    var ids = List.of(target.id().value());
    boolean exists = target.kind() == ASSET
        ? !db.instanceRows(space, ids).isEmpty() : !db.groupRows(space, ids).isEmpty();
    require(exists, "/target", "RELATION_ENDPOINT_MISSING");
  }

  Resolved nearest(Location target) {
    checkTarget(target);
    var seen = new HashSet<Location>();
    var level = Set.of(target);

    while (!level.isEmpty()) {
      level.forEach(grant::location);
      var page = List.copyOf(level);
      var rows = new ArrayList<DefaultRow>();
      for (int i = 0; i < page.size(); i += 100)
        rows.addAll(db.defaults(space, page.subList(i, Math.min(i + 100, page.size()))));

      for (var row : rows) grant.resource(reference(row));
      require(rows.size() <= 1, "/calendar", "CALENDAR_SOURCE_AMBIGUOUS");
      if (!rows.isEmpty()) {
        var row = rows.get(0);
        return new Resolved(reference(row), new Location(LocationKind.valueOf(row.kind()), new Identity(row.id())));
      }

      seen.addAll(level);
      var next = new HashSet<Location>();
      for (int i = 0; i < page.size(); i += 100)
        parents(page.subList(i, Math.min(i + 100, page.size())), next);
      next.removeAll(seen);
      level = next;
    }
    throw AssetDirectory.failure("/calendar", "CALENDAR_SOURCE_MISSING");
  }

  private AssetResourceRef reference(DefaultRow row) {
    return new AssetResourceRef(grant.access().space(), PRODUCTION_CALENDAR,
        new Identity(row.calendar()), new Revision(row.version()));
  }

  private void parents(List<Location> batch, Set<Location> next) {
    var assets = batch.stream().filter(item -> item.kind() == ASSET).map(item -> item.id().value()).toList();
    if (!assets.isEmpty()) {
      for (String group : db.ownersOfMember(space, assets))
        next.add(new Location(GROUP, new Identity(group)));
    }

    var ids = batch.stream().map(item -> item.id().value()).distinct().toList();
    var targets = Set.copyOf(batch);
    for (var edge : db.parents(space, ids)) {
      var kind = edge.kind() == Relation.TREE ? GROUP : ASSET;
      if (targets.contains(new Location(kind, new Identity(edge.target()))))
        next.add(new Location(edge.kind() == Relation.PART ? ASSET : GROUP, new Identity(edge.parent())));
    }
  }
}
