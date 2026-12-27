import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.AssetDirectory;
import io.gewu.platform.asset.AssetDirectory.*;
import io.gewu.platform.asset.persistence.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.json.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 独立停写维护入口。DDL 在事务外先行，全部空间对账成功才一起提交。 */
class CatalogMigration {
  enum Operation { upgrade, verify, rollback }
  static final JsonMapper JSON = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

  public static void main(String[] args) throws Exception {
    if (args.length != 2) throw new IllegalArgumentException("upgrade|verify|rollback jdbc.properties");
    var operation = Operation.valueOf(args[0]);
    var properties = new Properties();
    try (var input = Files.newBufferedReader(Path.of(args[1]), StandardCharsets.UTF_8)) {
      properties.load(input);
    }
    var source = new MysqlDataSource();
    source.setURL(properties.getProperty("jdbc.url"));
    source.setUser(properties.getProperty("jdbc.username"));
    source.setPassword(properties.getProperty("jdbc.password"));

    var results = new CatalogSessions(source).transaction(db -> {
      var history = history(db);
      var report = new ArrayList<String>();
      String after = "";
      while (true) {
        var spaces = db.spaces(after);
        if (spaces.isEmpty()) break;
        for (var space : spaces) {
          new Identity(space);
          report.add(space + " " + migrate(db, space, operation, history));
        }
        after = spaces.get(spaces.size() - 1);
      }
      return report;
    });
    results.forEach(System.out::println);
    System.out.println(operation + " committed spaces=" + results.size());
  }

  private static void check(boolean valid, String reason) {
    if (!valid) throw new IllegalStateException(reason);
  }

  /** 历史快照可能不属于任何现存机组。逐份验原摘要，只留精确引用供持有关系与目录核对。 */
  private static Map<Reference, Integer> history(CatalogMapper db) {
    var versions = new HashMap<Reference, Integer>();
    var codec = new AssetBindingSnapshotJsonCodec();
    CatalogMapper.Frozen frozen = null;
    while (true) {
      var page = db.snapshotsAfter(frozen);
      if (page.isEmpty()) break;
      for (var row : page) {
        var ref = JSON.treeToValue(JSON.readTree(row.body()).get("ref"), Reference.class);
        check(ref.spaceId().equals(row.space()) && ref.groupId().equals(row.groupId())
            && ref.revision().equals(row.revision()), "SNAPSHOT_KEY_CONFLICT");
        var scope = new ReadScope(new Identity(row.space()), Set.of(new Identity(row.groupId())));
        var snapshot = codec.readAny(row.body(), ref.contract(), scope);
        versions.put(ref, snapshot.formatVersion());
        frozen = row;
      }
    }

    int active = 0, released = 0;
    CatalogMapper.Ownership owner = null;
    while (true) {
      var page = db.ownersAfter(owner);
      if (page.isEmpty()) break;
      for (var row : page) {
        var ref = new Reference(row.space(), row.groupId(), row.revision(), row.digest());
        ref.contract();
        new Identity(row.owner());
        // 允许释放先到。无正文的终态也必须原样保留，禁止补造快照或复活持有。
        if (row.released()) released++;
        else {
          check(versions.containsKey(ref), "HOLDER_CONFLICT");
          active++;
        }
        owner = row;
      }
    }
    System.out.printf("v1=%d v2=%d active=%d released=%d%n",
        Collections.frequency(versions.values(), 1), Collections.frequency(versions.values(), 2), active, released);
    return versions;
  }

  record Counts(int templates, int specs, int assets, int points, int bindings,
                int groups, int members, int references) {
    static Counts stored(CatalogMapper db, String space) {
      return new Counts(db.countTemplate(space), db.countSpec(space), db.countInstance(space),
          db.countPoint(space), db.countBinding(space), db.countGroup(space),
          db.countMember(space), db.countVersion(space));
    }

    static Counts of(AssetDirectory directory) {
      var templates = directory.templates().values();
      var assets = directory.assets().values();
      var groups = directory.groups().values();
      return new Counts(templates.size(), templates.stream().mapToInt(t -> t.points().size()).sum(),
          assets.size(), assets.stream().mapToInt(a -> a.points().size()).sum(),
          (int) assets.stream().flatMap(a -> a.points().stream()).filter(p -> p.binding() != null).count(),
          groups.size(), groups.stream().mapToInt(g -> g.members().size()).sum(),
          groups.stream().mapToInt(g -> g.snapshots().size()).sum());
    }
  }

  private static AssetDirectory decode(String body) {
    var directory = JSON.readValue(body, AssetDirectory.class);
    check(JSON.readTree(body).equals(JSON.valueToTree(directory)), "LOSSY_DIRECTORY");
    return directory;
  }

  private static Counts migrate(CatalogMapper db, String space, Operation op, Map<Reference, Integer> history) {
    var old = db.legacy(space);
    // 老格式无法表达分版本继承、确认值或关系，禁止旧工具清空新版目录。
    check(!db.hasResources(space) && !db.hasReleases(space) && !db.hasRelations(space)
        && db.activeProductions(space, "").isEmpty(), "MODEL_MIGRATION_REQUIRED");
    var original = decode(old.body());
    var store = new DirectoryStore(db, space);
    var empty = new Counts(0, 0, 0, 0, 0, 0, 0, 0);
    if (!old.normalized()) {
      check(op != Operation.verify, "DIRECTORY_MIGRATION_REQUIRED");
      check(empty.equals(Counts.stored(db, space)) && db.countRemoved(space) == 0, "TARGET_OCCUPIED");
      validate(db, space, original, history);
      if (op == Operation.rollback) return Counts.of(original);

      store.insert(original.templates().values(), original.assets().values(),
          original.groups().values(), original.templates());
    } else {
      check(old.intact(), "LEGACY_WRITE_CONFLICT");
    }

    var current = store.all();
    var counts = Counts.of(current);
    check(counts.equals(Counts.stored(db, space)), "ROW_COUNT_CONFLICT");
    if (old.edits() == 0) check(current.equals(original), "DIRECTORY_CONFLICT");
    else checkContinuity(original, current);
    validate(db, space, current, history);
    var ids = new ArrayList<>(current.assets().keySet());
    for (int i = 0; i < ids.size(); i += 100) {
      for (var row : db.instanceRows(space, ids.subList(i, Math.min(i + 100, ids.size()))))
        check(current.templates().get(row.templateId()).revision().equals(row.templateRevision()),
            "TEMPLATE_REVISION_CONFLICT");
    }

    if (op == Operation.rollback) {
      // 原样回退未编辑正文。已有编辑则反向装配，超过旧写入上限时禁止截断或退回陈旧正文。
      var body = old.edits() == 0 ? old.body() : JSON.writeValueAsString(current);
      check(body.getBytes(StandardCharsets.UTF_8).length <= 1_048_576, "ROLLBACK_DIRECTORY_LIMIT");
      db.restore(space, body);
      check(decode(db.legacy(space).body()).equals(current), "ROLLBACK_CONFLICT");

      db.clearVersion(space);
      db.clearMember(space);
      db.clearGroup(space);
      db.clearBinding(space);
      db.clearPoint(space);
      db.clearInstance(space);
      db.clearSpec(space);
      db.clearTemplate(space);
      check(empty.equals(Counts.stored(db, space)) && db.countRemoved(space) == 0, "ROLLBACK_RESIDUE");
    } else if (!old.normalized()) {
      db.activate(space);
      check(Boolean.TRUE.equals(db.normalized(space, false)), "ACTIVATION_FAILED");
    }
    return counts;
  }

  private static void revision(String value) {
    long number = Long.parseLong(value);
    check(number > 0 && value.equals(Long.toString(number)), "INVALID_REVISION");
  }

  /** 当前接口只允许扩展、换绑、增减成员及追加快照。旧身份消失或同修订异文不能回写旧表。 */
  private static void checkContinuity(AssetDirectory before, AssetDirectory after) {
    check(after.templates().entrySet().containsAll(before.templates().entrySet()), "TEMPLATE_CONFLICT");
    before.assets().forEach((id, asset) -> {
      var current = after.assets().get(id);
      check(current != null && current.name().equals(asset.name()) && current.templateId().equals(asset.templateId())
          && current.points().size() >= asset.points().size(), "INSTANCE_CONFLICT");
      checkRevision(asset.revision(), current.revision(), asset.equals(current));
      for (int i = 0; i < asset.points().size(); i++) {
        var p = asset.points().get(i);
        var next = current.points().get(i);
        check(next.equals(new Point(p.businessPointId(), p.templatePointId(), p.name(), p.pointCode(),
            p.type(), p.unit(), next.binding())), "POINT_CONFLICT");
        if (p.binding() != null) {
          check(next.binding() != null, "MISSING_BINDING");
          checkRevision(p.binding().bindingRevision(), next.binding().bindingRevision(), p.equals(next));
        }
      }
    });
    before.groups().forEach((id, group) -> {
      var current = after.groups().get(id);
      int size = group.snapshots().size();
      check(current != null && current.snapshots().size() >= size
          && current.snapshots().subList(0, size).equals(group.snapshots()), "GROUP_CONFLICT");
      checkRevision(group.revision(), current.revision(), group.equals(current));
    });
  }

  private static void checkRevision(String previous, String current, boolean identical) {
    int order = new Revision(current).compareTo(new Revision(previous));
    check(order > 0 || (order == 0 && identical), "REVISION_CONFLICT");
  }

  private static void validate(CatalogMapper db, String space, AssetDirectory directory,
                               Map<Reference, Integer> history) {
    var expected = new HashMap<Origin, List<Point>>();
    directory.templates().forEach((id, template) -> {
      new Identity(id);
      revision(template.revision());
      check(id.equals(template.templateId()) && !template.points().isEmpty(), "INVALID_TEMPLATE");
    });
    directory.assets().forEach((id, asset) -> {
      new Identity(id);
      revision(asset.revision());
      var template = directory.templates().get(asset.templateId());
      check(id.equals(asset.assetId()) && template != null, "INVALID_INSTANCE");
      var specs = new HashSet<>(template.points());
      for (var p : asset.points()) {
        new Identity(p.businessPointId());
        if (p.templatePointId() != null)
          check(specs.remove(new Spec(p.templatePointId(), p.name(), p.pointCode(), p.type(), p.unit())),
              "INHERITANCE_CONFLICT");
        var b = p.binding();
        if (b == null) continue;
        revision(b.bindingRevision());
        check(space.equals(b.stream().spaceId()), "BINDING_SPACE_CONFLICT");
        expected.computeIfAbsent(b.stream(), ignored -> new ArrayList<>()).add(p);
      }
      check(specs.isEmpty(), "MISSING_POINT");
    });
    directory.groups().forEach((id, group) -> {
      new Identity(id);
      revision(group.revision());
      check(id.equals(group.groupId()) && !group.members().isEmpty()
          && directory.assets().keySet().containsAll(group.members()), "INVALID_MEMBERS");
      for (var ref : group.snapshots())
        check(space.equals(ref.spaceId()) && id.equals(ref.groupId()) && Integer.valueOf(1).equals(history.get(ref)),
            "INVALID_DIRECTORY_REFERENCE");
    });

    // 依来源修订分组核验采集登记，不通过当前模板或机组猜测历史绑定。
    expected.forEach((origin, points) -> {
      var ref = new DataStreamContract.StreamRef(new Identity(space), new Identity(origin.sourceInstanceId()),
          new Identity(origin.streamId()), new Revision(origin.streamRevision()), new Revision(origin.parserRevision()));
      var body = db.stream(ref);
      check(body != null, "STREAM_CONFLICT");
      var stream = new DataStreamJsonCodec().readStream(body);
      check(ref.equals(stream.ref()), "STREAM_CONFLICT");
      var fields = new HashMap<String, DataStreamContract.PointField>();
      stream.fields().forEach(field -> fields.put(field.fieldPath(), field));
      var rows = new ArrayList<CatalogMapper.Row>();
      for (var point : points) {
        var b = point.binding();
        var field = fields.get(b.fieldPath());
        check(field != null && field.pointCode().value().equals(point.pointCode())
            && field.type().equals(ValueType.Primitive.valueOf(point.type()))
            && field.unit().equals(point.unit()), "FIELD_CONFLICT");
        rows.add(new CatalogMapper.Row(b.deviceId(), b.fieldPath(), b.acquisitionPointId()));
      }
      var devices = rows.stream().map(CatalogMapper.Row::deviceId).distinct().toList();
      var registered = new HashSet<CatalogMapper.Row>();
      for (int i = 0; i < devices.size(); i += 100)
        registered.addAll(db.selectPoints(ref, devices.subList(i, Math.min(i + 100, devices.size()))));
      check(registered.containsAll(rows), "UNREGISTERED_BINDING");
    });
  }
}
