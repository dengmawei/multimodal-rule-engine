package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;

import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.persistence.CatalogMapper;
import io.gewu.platform.asset.persistence.CatalogSessions;
import io.gewu.platform.asset.persistence.DirectoryStore;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PointEvent;
import io.gewu.platform.contracts.Revision;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 资产侧持有点与来源。控制侧提供冻结的实际影响边，不能从规则名或同名模板推导连接。 */
public final class PointProduction {
  public record Key(String assetId, String businessPointId) {
    public Key {
      new Identity(assetId);
      new Identity(businessPointId);
    }
  }

  public enum Kind { VALUE, TRIGGER, STATE, MEMBER, VALIDITY, REQUIRED }
  public record Input(Key point, Kind kind, String role) {
    public Input {
      Objects.requireNonNull(point);
      Objects.requireNonNull(kind);
      new Identity(role);
    }
  }

  public record Write(Key point, String pointCode, String type, String unit, boolean create,
                      String nodeId, String field, String bindingRevision, List<Input> inputs) {
    public Write {
      Objects.requireNonNull(point);
      validatePoint(pointCode, pointCode, type, unit);
      new Identity(nodeId);
      new Identity(field);
      new Revision(bindingRevision);
      inputs = List.copyOf(inputs);
      if (inputs.isEmpty() || inputs.size() > 10000) throw new IllegalArgumentException("IMPACT_REQUIRED");
    }
  }

  public record Plan(String graphId, String graphRevision, String directoryRevision, List<Write> writes) {
    public Plan {
      new Identity(graphId);
      new Revision(graphRevision);
      new Revision(directoryRevision);
      writes = List.copyOf(writes);
      if (writes.isEmpty() || writes.size() > 1000) throw new IllegalArgumentException("OUTPUT_LIMIT");
    }
  }

  /** 前任请求只允许同图、同一组写点的整批换版。冻结摘要参与防重，旧请求仍按原文查证。 */
  public record Change(Plan plan, String previousRequest, PackageDigest frozenDigest) {
    public Change {
      Objects.requireNonNull(plan);
      if (previousRequest != null) new Identity(previousRequest);
    }
  }

  /** 由控制宿主从已核权的发布命令恢复。请求标识只在所属空间内唯一，不能单独充当释放凭据。 */
  public record Publication(String spaceId, String requestId, Change change) {
    public Publication(String spaceId, String requestId, Plan plan) {
      this(spaceId, requestId, new Change(plan, null, null));
    }

    public Plan plan() {
      return change.plan;
    }

    private String digest() {
      return change.frozenDigest == null ? null : change.frozenDigest.value();
    }

    public Publication {
      new Identity(spaceId);
      new Identity(requestId);
      Objects.requireNonNull(change);
    }

    void authorize(Access access) {
      access.check(true);
      if (!spaceId.equals(access.space().value())) throw new SecurityException("SCOPE_DENIED");
    }

    String phase(CatalogMapper.Production row) {
      require(row != null, "/request", "REQUEST_NOT_FOUND");
      require(requestId.equals(row.requestId()) && JSON.writeValueAsString(plan()).equals(row.planBody())
          && Objects.equals(change.previousRequest, row.previousRequestId())
          && Objects.equals(digest(), row.frozenPlanDigest()),
          "/request", "REQUEST_CONFLICT");
      return row.phase();
    }
  }

  public enum Decision { UNKNOWN, COMMITTED, ABORTED }

  public record Edge(Key from, Key to, Kind kind, String role, String graphId, String graphRevision,
                     String nodeId, String field, String bindingRevision, String phase) {}
  public record Check(String directoryRevision, List<String> issues, List<Edge> edges, List<Edge> cycle) {}
  public record Detail(String spaceId, Key point, String directoryRevision, String source,
                       List<Edge> upstream, List<Edge> downstream, boolean restricted,
                       String bindingRevision, PointActivity.View activity) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final CatalogSessions sessions;

  PointProduction(CatalogSessions sessions) {
    this.sessions = sessions;
  }

  private record Entry(Plan plan, String phase, String request) {}

  /** 资产编辑只需读取未决的占位。已绑定点由实体表的唯一键继续保护。 */
  static PointReservations pending(CatalogMapper db, String space) {
    var result = new PointReservations();
    String after = "";
    while (true) {
      var page = db.pendingProductions(space, after);
      for (var row : page)
        JSON.readValue(row.planBody(), Plan.class).writes.forEach(result::retain);
      if (page.size() < 100) return result;
      after = page.get(page.size() - 1).requestId();
    }
  }

  private static List<Entry> active(CatalogMapper db, String space) {
    var result = new ArrayList<Entry>();
    String after = "";
    while (true) {
      var page = db.activeProductions(space, after);
      for (var row : page)
        result.add(new Entry(JSON.readValue(row.planBody(), Plan.class), row.phase(), row.requestId()));
      if (page.size() < 100) return result;
      after = page.get(page.size() - 1).requestId();
    }
  }

  static Set<String> occupied(CatalogMapper db, String space) {
    var ids = new HashSet<String>();
    for (var entry : active(db, space)) {
      for (var write : entry.plan.writes) {
        ids.add(write.point.businessPointId);
        // 决定前禁止直报换绑改变已核对的实际输入，决定后按原有快照与换绑规则管理。
        if (entry.phase.equals("RESERVED"))
          for (var input : write.inputs) ids.add(input.point.businessPointId);
      }
    }
    return ids;
  }

  private static List<Edge> edges(List<Entry> entries) {
    var result = new ArrayList<Edge>();
    for (var entry : entries) {
      var plan = entry.plan;
      for (var write : plan.writes)
        for (var input : write.inputs)
          result.add(new Edge(input.point, write.point, input.kind, input.role, plan.graphId,
              plan.graphRevision, write.nodeId, write.field, write.bindingRevision, entry.phase));
    }
    return result;
  }

  // 迭代深搜保留回边起点和完整证据。已退出的独立分支不会被当作当前路径。
  static List<Edge> cycle(List<Edge> edges) {
    var outgoing = new LinkedHashMap<Key, List<Edge>>();
    for (var edge : edges) outgoing.computeIfAbsent(edge.from, k -> new ArrayList<>()).add(edge);
    var visited = new HashSet<Key>();
    var path = new LinkedHashMap<Key, Edge>();
    var stack = new ArrayDeque<Iterator<Edge>>();
    for (var root : outgoing.keySet()) {
      if (!visited.add(root)) continue;
      path.put(root, null);
      stack.push(outgoing.get(root).iterator());
      Key current = root;
      while (!stack.isEmpty()) {
        if (!stack.peek().hasNext()) {
          stack.pop();
          var via = path.remove(current);
          if (via != null) current = via.from;
          continue;
        }
        var edge = stack.peek().next();
        if (path.containsKey(edge.to)) {
          var result = new ArrayList<Edge>();
          for (var key = current; !key.equals(edge.to); key = path.get(key).from) result.add(path.get(key));
          Collections.reverse(result);
          result.add(edge);
          return result;
        }
        if (!visited.add(edge.to)) continue;
        current = edge.to;
        path.put(current, edge);
        stack.push(outgoing.getOrDefault(current, List.of()).iterator());
      }
    }
    return List.of();
  }

  private static List<Edge> reach(List<Edge> edges, Collection<Key> start, boolean reverse) {
    var index = new HashMap<Key, List<Edge>>();
    for (var edge : edges)
      index.computeIfAbsent(reverse ? edge.to : edge.from, k -> new ArrayList<>()).add(edge);
    var result = new ArrayList<Edge>();
    var seen = new HashSet<Key>();
    var queue = new ArrayDeque<>(start);
    while (!queue.isEmpty()) {
      var key = queue.remove();
      if (!seen.add(key)) continue;
      for (var edge : index.getOrDefault(key, List.of())) {
        result.add(edge);
        queue.add(reverse ? edge.from : edge.to);
      }
    }
    return result;
  }

  public Detail detail(Access access, Key key) {
    access.check(false);
    return sessions.read(db -> detail(db, access, key, false));
  }

  private Detail detail(CatalogMapper db, Access access, Key key, boolean lock) {
    String space = access.space().value();
    var store = new DirectoryStore(db, space);
    store.open(lock);
    var directory = AssetDirectory.empty();
    store.load(directory, AssetDirectory.Kind.ASSET, List.of(key.assetId));
    var asset = directory.assets().get(key.assetId);
    require(asset != null, "/asset", "ASSET_NOT_FOUND");
    var point = asset.points().stream().filter(p -> p.businessPointId().equals(key.businessPointId))
        .findFirst().orElseThrow(() -> failure("/point", "POINT_NOT_FOUND"));

    // 待决边参与影响查询，但在新版本决定前，来源与观测仍归原绑定。观测原因不能穿越待决边。
    var entries = active(db, space);
    if (lock) entries.removeIf(entry -> !entry.phase.equals("BOUND"));
    entries.sort(Comparator.comparing(Entry::phase));
    var all = edges(entries);
    var owner = all.stream().filter(edge -> edge.to.equals(key)).findFirst().orElse(null);
    boolean hidden = !access.writable();
    var direct = point.binding();
    String source = direct != null ? "DIRECT" : owner == null ? "UNBOUND" : owner.phase;
    var binding = direct != null ? direct.bindingRevision() : owner == null ? null : owner.bindingRevision;
    var window = hidden || binding == null || lock || source.equals("RESERVED")
        ? null : readWindow(db, space, key, binding);
    var up = hidden ? List.<Edge>of() : reach(all, List.of(key), true);
    var down = hidden ? List.<Edge>of() : reach(all, List.of(key), false);
    var revision = store.revision();
    access.check(false);
    return new Detail(space, key, revision, source, up, down, hidden, binding, window == null ? null : window.view());
  }

  private static PointActivity.Window readWindow(CatalogMapper db, String space, Key key, String binding) {
    var body = db.activity(space, key.assetId, key.businessPointId, binding);
    return body == null ? null : JSON.readValue(body, PointActivity.Window.class);
  }

  /** Worker 仅交付已确认的单点末页。空间和目标取自原发布，写入仍由资产事务复核绑定和实际影响边。 */
  public void observeCommitted(Access access, Publication owner, Key key, long epoch, long sequence,
                               Instant observedAt, long head, List<PointEvent> events,
                               List<PointActivity.Cursor> cursors) {
    access.check(true);
    owner.authorize(access);

    var point = new BusinessPointKey(new Identity(owner.spaceId()), new Identity(key.assetId()),
        new Identity(key.businessPointId()));
    var window = PointActivity.committed(point, epoch, sequence, observedAt, head, events, cursors);
    observe(access, owner, key, window);
  }

  /** 直报投影不能代替规则来源提交观测。 */
  public void observe(Access access, Key key, PointActivity.Window window) {
    observe(access, null, key, window);
  }

  /** 仅供受信宿主投影。虚拟点必须属于已绑定的原发布，试算、预留和其他规则均无写权。 */
  public void observe(Access access, Publication owner, Key key, PointActivity.Window window) {
    access.check(true);
    if (owner != null) owner.authorize(access);

    sessions.transaction(db -> {
      var current = detail(db, access, key, true);
      if (owner != null) {
        var writes = boundWrites(db, owner);
        require(writes.stream().anyMatch(w -> w.point.equals(key)
            && w.bindingRevision.equals(window.bindingRevision())), "/point", "POINT_WRITE_DENIED");
      }
      require((owner == null ? "DIRECT" : "BOUND").equals(current.source)
          && window.bindingRevision().equals(current.bindingRevision), "/point", "POINT_SOURCE_CHANGED");
      var causes = new HashSet<Key>();
      for (var edge : current.upstream) if (edge.phase.equals("BOUND")) causes.add(edge.from);
      for (var event : window.events())
        require(event.cause() == null || causes.contains(event.cause()), "/point", "POINT_CAUSE_UNKNOWN");

      if (window.advances(readWindow(db, current.spaceId, key, current.bindingRevision))) {
        db.putActivity(current.spaceId, key.assetId, key.businessPointId, current.bindingRevision,
            JSON.writeValueAsString(window));
      }
      access.check(true);
      return null;
    });
  }

  /** 只读候选不能登记边或签发运行许可。范围修订变化后必须重新核对。 */
  public Check preview(Access access, Plan plan) {
    return previewChange(access, new Change(plan, null, null));
  }

  public Check previewChange(Access access, Change change) {
    access.check(true);
    return sessions.read(db -> {
      var store = new DirectoryStore(db, access.space().value());
      store.open(false);
      var result = inspect(db, store, access, change.plan, change.previousRequest, null);
      access.check(true);
      return result;
    });
  }

  private static void verifyReplacement(List<Entry> entries, String previous, Plan plan) {
    var owner = entries.stream().filter(e -> e.request.equals(previous) && e.phase.equals("BOUND"))
        .findFirst().orElseThrow(() -> failure("/previousRequest", "POINT_PRODUCER_CONFLICT"));
    var prior = owner.plan();
    require(prior.graphId.equals(plan.graphId) && prior.writes.size() == plan.writes.size()
        && new Revision(plan.graphRevision).compareTo(new Revision(prior.graphRevision)) > 0,
        "/graphRevision", "POINT_PRODUCER_CONFLICT");

    var bindings = new HashMap<Key, Revision>();
    for (var write : prior.writes) bindings.put(write.point, new Revision(write.bindingRevision));
    for (var write : plan.writes) {
      var old = bindings.remove(write.point);
      require(!write.create && old != null && new Revision(write.bindingRevision).compareTo(old) > 0,
          "/writes", "POINT_PRODUCER_CONFLICT");
    }
  }

  private static Check inspect(CatalogMapper db, DirectoryStore store, Access access, Plan plan,
                               String previous, String committing) {
    var issues = new LinkedHashSet<String>();
    var revision = store.revision();
    // 预留时严格核对目录版本。此后已锁定目标身份、扩展许可和输入来源，
    // 结算按原计划逐点复核，其他实例的编辑或独立预留不能使已提交的发布永久悬挂。
    if (committing == null && !plan.directoryRevision.equals(revision)) issues.add("STALE_DIRECTORY");
    var entries = active(db, access.space().value());
    entries.removeIf(entry -> entry.request.equals(committing));
    // 校验前任所有权后仅让出本次的写点。旧边在提交前仍可运行，其他预留也必须参加防环。
    if (previous != null) verifyReplacement(entries, previous, plan);
    var occupied = new HashSet<String>();
    var pending = new PointReservations();
    var sources = new HashSet<Key>();
    for (var entry : entries) {
      for (var write : entry.plan.writes) {
        if (!entry.request.equals(previous)) occupied.add(write.point.businessPointId);
        if (entry.phase.equals("RESERVED")) pending.retain(write);
        if (entry.phase.equals("BOUND")) sources.add(write.point);
      }
    }

    var ids = new LinkedHashSet<String>();
    var outputs = new LinkedHashSet<Key>();
    for (var write : plan.writes) {
      outputs.add(write.point);
      ids.add(write.point.assetId);
      for (var input : write.inputs) ids.add(input.point.assetId);
    }
    var directory = AssetDirectory.empty();
    store.load(directory, AssetDirectory.Kind.ASSET, List.copyOf(ids));
    var assets = directory.assets();
    store.load(directory, AssetDirectory.Kind.TEMPLATE,
        assets.values().stream().map(Asset::templateId).distinct().toList());
    var versions = store.versions(directory.templates().values());
    var points = new HashMap<Key, Point>();
    for (var asset : assets.values())
      for (var p : asset.points()) {
        var key = new Key(asset.assetId(), p.businessPointId());
        points.put(key, p);
        if (p.binding() != null) sources.add(key);
      }

    var additions = new ArrayList<String>();
    for (var write : plan.writes) {
      var key = write.point;
      var asset = assets.get(key.assetId);
      if (!occupied.add(key.businessPointId)) issues.add("POINT_PRODUCER_CONFLICT");
      if (asset == null) issues.add("ASSET_NOT_FOUND");
      else if (write.create) {
        additions.add(key.businessPointId);
        var version = AssetModel.version(versions, asset.templateId(), store.inherited().get(key.assetId));
        if (!version.allowExtensions() || pending.conflicts(key.assetId, key.businessPointId, write.pointCode)
            || asset.points().stream().anyMatch(p -> p.pointCode().equals(write.pointCode)))
          issues.add("CREATE_CONFLICT");
        pending.retain(write);
      } else {
        var point = points.get(key);
        if (point == null || !point.pointCode().equals(write.pointCode)
            || !point.type().equals(write.type) || !point.unit().equals(write.unit)) issues.add("POINT_MISMATCH");
        else if (point.binding() != null) issues.add("DIRECT_SOURCE");
      }
      for (var input : write.inputs)
        if (!sources.contains(input.point) && !outputs.contains(input.point)) issues.add("UNBOUND_INPUT");
    }
    if (store.occupied(AssetDirectory.Kind.ASSET, additions)) issues.add("CREATE_CONFLICT");

    entries.add(new Entry(plan, "CANDIDATE", null));
    var all = edges(entries);
    var loop = cycle(all);
    if (!loop.isEmpty()) issues.add("DEPENDENCY_CYCLE");
    var paths = new LinkedHashSet<>(reach(all, outputs, true));
    paths.addAll(reach(all, outputs, false));
    return new Check(revision, List.copyOf(issues), List.copyOf(paths), loop);
  }

  /** 只查原命令，未找到不能推断为失败。查证不会补建目录或再次发起预留。 */
  public String query(Access access, Publication owner) {
    owner.authorize(access);
    return sessions.read(db -> {
      new DirectoryStore(db, owner.spaceId).open(false);
      var phase = owner.phase(db.production(owner.spaceId, owner.requestId));
      access.check(true);
      return phase;
    });
  }

  /** 供正式宿主一次核对全部输出。只证明来源归属，运行代次与运行门仍由控制侧核验。 */
  public List<Write> boundWrites(Access access, Publication owner) {
    owner.authorize(access);
    return sessions.read(db -> {
      new DirectoryStore(db, owner.spaceId).open(false);
      var writes = boundWrites(db, owner);
      access.check(true);
      return writes;
    });
  }

  private static List<Write> boundWrites(CatalogMapper db, Publication owner) {
    var phase = owner.phase(db.production(owner.spaceId, owner.requestId));
    require("BOUND".equals(phase), "/request", "POINT_WRITE_DENIED");
    return owner.plan().writes;
  }

  /** 只接受已核权的冻结发布计划。预留只占用来源与拟建身份，不修改实例点。 */
  public String reserve(Access access, Publication owner) {
    owner.authorize(access);
    String space = owner.spaceId;
    return sessions.transaction(db -> {
      var store = new DirectoryStore(db, space);
      store.open(true);
      var prior = db.production(space, owner.requestId);
      if (prior != null) {
        var phase = owner.phase(prior);
        access.check(true);
        return phase;
      }

      var check = inspect(db, store, access, owner.plan(), owner.change.previousRequest, null);
      if (!check.issues.isEmpty()) throw failure("/writes", check.issues.get(0));
      db.reserveProduction(space, owner.requestId, JSON.writeValueAsString(owner.plan()),
          owner.change.previousRequest, owner.digest());
      db.edited(space);
      access.check(true);
      return "RESERVED";
    });
  }

  /** 未知决定只能查证。已确认中止仅释放原预留，已绑定的来源和历史引用始终保留。 */
  public String decide(Access access, Publication owner, Decision decision) {
    owner.authorize(access);
    if (Objects.requireNonNull(decision) == Decision.UNKNOWN) return query(access, owner);
    String space = owner.spaceId;
    String request = owner.requestId;

    return sessions.transaction(db -> {
      var store = new DirectoryStore(db, space);
      store.open(true);
      var prior = db.production(space, request);
      // 确认中止可能先于迟到的预留。只登记该请求的终态，不占点、不推进目录修订。
      if (prior == null && decision == Decision.ABORTED) {
        db.recordAbortedProduction(space, request, JSON.writeValueAsString(owner.plan()),
            owner.change.previousRequest, owner.digest());
        access.check(true);
        return "RELEASED";
      }

      String phase = decision == Decision.COMMITTED ? "BOUND" : "RELEASED";
      String previous = owner.phase(prior);
      if (previous.equals(phase) || decision == Decision.COMMITTED && previous.equals("SUPERSEDED")) {
        access.check(true);
        return previous;
      }
      require(previous.equals("RESERVED"), "/request", "DECISION_CONFLICT");

      // 追加点、推进实例与机组修订、切换写权同事务提交，任一步失败都回到原预留。
      if (decision == Decision.COMMITTED) {
        var plan = owner.plan();
        var check = inspect(db, store, access, plan, owner.change.previousRequest, request);
        if (!check.issues.isEmpty()) throw failure("/writes", check.issues.get(0));
        var directory = AssetDirectory.empty();
        var additions = plan.writes.stream().filter(Write::create).toList();
        store.load(directory, AssetDirectory.Kind.ASSET,
            additions.stream().map(w -> w.point.assetId).distinct().toList());
        var before = new TreeMap<>(directory.assets());
        for (var write : additions) {
          var asset = directory.assets().get(write.point.assetId);
          directory.extend(asset, new Extension(write.point.businessPointId, write.pointCode,
              write.pointCode, write.type, write.unit));
        }
        store.appendPoints(before, directory.assets());

        // 新旧来源在同一空间锁和事务中切换。撤销或失败不影响旧写权，历史请求保留终态。
        if (owner.change.previousRequest != null)
          require(db.supersedeProduction(space, owner.change.previousRequest) == 1, "/request", "DECISION_CONFLICT");
      }
      require(db.finishProduction(space, request, phase) == 1, "/request", "DECISION_CONFLICT");
      db.edited(space);
      access.check(true);
      return phase;
    });
  }
}
