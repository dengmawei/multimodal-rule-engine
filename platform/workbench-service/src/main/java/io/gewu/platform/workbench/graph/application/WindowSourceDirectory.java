package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.ExecutionPlan.Connector;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.*;
import java.util.function.Supplier;

/** 来源清单由宿主按已安装的包和获准的连接器发布。身份来自本次会话，禁止按机组跨主体复用。 */
public final class WindowSourceDirectory implements ScenarioWindowSource {
  public static final String TYPE = "gewu.industrial.window-reading";
  private final GraphSaveCoordinator permissions;
  private final Supplier<String> grants;
  private final Supplier<String> alarmGrants;

  public WindowSourceDirectory(GraphSaveCoordinator permissions, Supplier<String> grants) {
    this(permissions, grants, () -> "[]");
  }

  public WindowSourceDirectory(GraphSaveCoordinator permissions, Supplier<String> grants,
                               Supplier<String> alarmGrants) {
    this.alarmGrants = alarmGrants;
    this.permissions = permissions;
    this.grants = grants;
  }

  public record Grant(String tenantId, String orgId, String spaceId, String actorId,
                      String groupId, String groupRevision, String bindingDigest,
                      String snapshotRevision, String snapshotDigest, String packageDigest,
                      long generation, String connectorDigest, long expiresAtMillis) {
    Approval approval(boolean alarm) {
      if (alarm && !Objects.equals(snapshotDigest, connectorDigest))
        throw new IllegalArgumentException("ALARM_SOURCE_MISMATCH");
      var ref = new AssetBindingSnapshot.SnapshotRef(new Identity(spaceId), new Identity(groupId),
          new Revision(snapshotRevision), new PackageDigest(snapshotDigest));
      var connector = new Connector(new Identity(
          alarm ? "group-temperature-snapshot" : "window-readings"), new PackageDigest(connectorDigest));
      return new Approval(new GraphPackageBinding(packageDigest,
          alarm ? io.gewu.platform.plan.AlarmPlan.TYPES.get(0) : TYPE, generation), "{}", connector, ref);
    }
  }

  @Override
  public Optional<Approval> resolve(String bearer, Identity space, Identity group, Revision revision,
                                    PackageDigest digest) {
    return resolve(bearer, space, group, revision, digest, false);
  }

  @Override public Optional<Approval> alarm(String bearer, Identity space, Identity group, Revision revision,
                                             PackageDigest digest) {
    return resolve(bearer, space, group, revision, digest, true);
  }

  private Optional<Approval> resolve(String bearer, Identity space, Identity group, Revision revision,
                                     PackageDigest digest, boolean alarm) {
    var invalid = alarm ? "ALARM_SOURCE_DIRECTORY_INVALID" : "WINDOW_SOURCE_DIRECTORY_INVALID";
    Grant[] rows;
    try {
      rows = Objects.requireNonNull(GraphDocuments.decode((alarm ? alarmGrants : grants).get(), Grant[].class));
      for (var row : rows) row.approval(alarm);
    } catch (RuntimeException malformed) {
      throw new GraphException(invalid, 503);
    }
    var scoped = Arrays.stream(rows).filter(row -> space.value().equals(row.spaceId())
        && group.value().equals(row.groupId())).toList();
    if (scoped.isEmpty()) return Optional.empty();

    var actor = permissions.authorize(bearer, space.value(), false);
    var matches = scoped.stream().filter(row -> actor.tenantId().equals(row.tenantId())
        && actor.orgId().equals(row.orgId()) && actor.actorId().equals(row.actorId())
        && revision.value().equals(row.groupRevision()) && digest.value().equals(row.bindingDigest())
        && row.expiresAtMillis() > System.currentTimeMillis()).toList();
    if (matches.isEmpty()) throw new GraphException("ACCESS_DENIED", 403);
    if (matches.size() != 1) throw new GraphException(invalid, 503);

    return Optional.of(matches.get(0).approval(alarm));
  }
}
