import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.CatalogSync.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.ingress.*;
import io.gewu.platform.json.*;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** 对照合成文件、实际回环 HTTP 和临时资产库。另一个进程独立复查持久版本与点号。 */
class CatalogSyncProbe {
  static final Identity SPACE = new Identity("plant-a");
  static final AssetCatalog.Grant WRITE = new AssetCatalog.Grant(new ReadScope(SPACE, Set.of()), true, false);
  static final Optional<SourceBatch> LOCAL = Optional.empty();

  static void equal(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + " got " + actual);
  }

  static void reject(String code, Runnable action) {
    try {
      action.run();
      throw new AssertionError("accepted " + code);
    } catch (IllegalArgumentException | RunStartException | SecurityException failure) {
      equal(code, failure.getMessage());
    }
  }

  static Map<Identity, Map<String, Identity>> mapping(Review review, String prefix) {
    var result = new HashMap<Identity, Map<String, Identity>>();
    for (var row : review.rows()) {
      equal(State.ADD, row.state());
      result.computeIfAbsent(new Identity(row.deviceId()), key -> new HashMap<>())
          .put(row.fieldPath(), new Identity(prefix + row.deviceId() + "-" + row.pointCode()));
    }
    return result;
  }

  static SourceBatch file(Path root, Source source, Method method) throws Exception {
    try (var input = Files.newInputStream(root.resolve("local/catalog." + method.name().toLowerCase(Locale.ROOT)))) {
      return CatalogFile.read(source, method, input);
    }
  }

  static DataStreamContract stream(Path root, String mode) throws Exception {
    return new DataStreamJsonCodec().readStream(Files.readString(root.resolve(mode + "/stream.json")));
  }

  static void discovery(Properties config, DataStreamContract local, AssetCatalog catalog) {
    var topic = config.getProperty("topic");
    var broker = new Properties();
    broker.setProperty("bootstrap.servers", config.getProperty("endpoint"));
    var source = new KafkaAcquisitionSource(broker, Set.of(topic));
    var acquisition = new AcquisitionService(SPACE, (token, space, write) -> {
      if (!token.equals("fixture")) throw new SecurityException();
      return new Actor("tenant", "org", space, "operator", "control", Long.MAX_VALUE);
    }, source, catalog);
    var ref = new DataStreamContract.StreamRef(SPACE, new Identity(config.getProperty("instance")),
        new Identity("discovered"), new Revision("1"), new Revision("1"));
    var stream = new DataStreamContract(1, ref, local.fields());
    var route = new CatalogSynchronization.Route(topic, stream, null, false);
    var service = new CatalogSynchronization(acquisition, catalog.synchronization(), Map.of(topic, route),
        Properties::new);
    var request = service.new Request("fixture", SPACE.value(), topic, true);
    var version = new Revision("9");
    var review = request.discover(version, 0, 0, 3);
    equal(4, review.rows().size());
    reject("INVALID_DISCOVERY_SAMPLE", () -> request.discover(new Revision("10"), 0, 0, 4));
    equal(review, request.current());
    equal(true, request.confirm(version, mapping(review, "sample-")).confirmed());
    equal(4, catalog.points(WRITE, stream).size());
    System.out.println("PASS Kafka discovery: 3 messages, 2 devices, 4 points; damaged batch rejected");
  }

  public static void main(String[] args) throws Exception {
    var config = new Properties();
    try (var input = Files.newInputStream(Path.of(args[0]))) { config.load(input); }
    var db = new MysqlDataSource();
    db.setURL(config.getProperty("jdbc.url"));
    db.setUser(config.getProperty("jdbc.username"));
    db.setPassword(config.getProperty("jdbc.password"));
    var catalog = new AssetCatalog(db);
    var sync = catalog.synchronization();
    var root = Path.of(args[1]);
    var local = stream(root, "local");
    var hybrid = stream(root, "hybrid");
    var source = Source.of(local.ref());
    var remote = Source.of(hybrid.ref());
    var csv = file(root, source, Method.CSV);
    var excel = file(root, source, Method.XLSX);
    equal(csv.entries(), excel.entries());
    var peer = new ExternalCatalog(URI.create(config.getProperty("complete")));
    var token = config.getProperty("token");
    var full = peer.fetch(remote, () -> token);

    if ("recover".equals(args[2])) {
      reject("STALE_SNAPSHOT", () -> sync.preview(WRITE, local, Method.CSV, csv));
      reject("STALE_SNAPSHOT", () -> sync.preview(WRITE, hybrid, Method.HTTP, full));
      equal("4", sync.current(WRITE, local, LOCAL).snapshotVersion());
      equal(4, catalog.points(WRITE, local).size());
      equal(6, catalog.points(WRITE, hybrid).size());
      System.out.println("PASS independent JVM: stale local and HTTP rejected, 4 + 6 points");
      return;
    }

    var draft = sync.preview(WRITE, local, Method.CSV, csv);
    equal(4, draft.rows().size());
    equal(draft, sync.preview(WRITE, local, Method.XLSX, excel));
    reject("STREAM_REVISION_CONFLICT", () -> catalog.points(WRITE, local));
    var devices = mapping(draft, "local-");
    var partial = Map.of(new Identity("D001"), devices.get(new Identity("D001")));
    reject("POINT_SET_MISMATCH", () -> sync.confirm(WRITE, local, csv.version(), LOCAL, partial));
    var reader = new AssetCatalog.Grant(WRITE.scope(), false, false, true, Long.MAX_VALUE);
    reject("SCOPE_DENIED", () -> sync.confirm(reader, local, csv.version(), LOCAL, devices));

    var pool = Executors.newFixedThreadPool(2);
    try {
      var gate = new CyclicBarrier(2);
      Callable<Review> confirm = () -> {
        gate.await();
        return sync.confirm(WRITE, local, csv.version(), LOCAL, devices);
      };
      var one = pool.submit(confirm);
      var two = pool.submit(confirm);
      equal(one.get(), two.get());
      equal(true, one.get().confirmed());
    } finally {
      pool.shutdownNow();
    }
    equal(4, catalog.points(WRITE, local).size());
    reject("ACQUISITION_POINT_CONFLICT",
        () -> sync.confirm(WRITE, local, csv.version(), LOCAL, mapping(draft, "other-")));

    var rows = new ArrayList<>(csv.entries());
    Collections.swap(rows, 0, 1);
    reject("SNAPSHOT_CONFLICT", () -> sync.preview(WRITE, local, Method.CSV,
        SourceBatch.local(source, csv.version(), rows)));
    var first = csv.entries().get(0);
    var changed = new Entry(first.deviceId(), first.deviceName(), "改名", first.field());
    var next = new Revision("4");
    var reduced = SourceBatch.local(source, next, List.of(changed, csv.entries().get(1)));
    var delta = sync.preview(WRITE, local, Method.CSV, reduced);
    equal(List.of(State.RENAME, State.MATCH, State.RETAIN, State.RETAIN),
        delta.rows().stream().map(Change::state).toList());
    reject("STALE_SNAPSHOT", () -> sync.confirm(WRITE, local, csv.version(), LOCAL, devices));
    sync.confirm(WRITE, local, next, LOCAL, Map.of());

    var wrong = new DataStreamContract.PointField("properties.other", first.field().pointCode(),
        first.field().type(), first.field().unit());
    var reuse = new Entry(first.deviceId(), first.deviceName(), first.pointName(), wrong);
    reject("POINT_CODE_REUSED", () -> sync.preview(WRITE, local, Method.CSV,
        SourceBatch.local(source, new Revision("5"), List.of(reuse, csv.entries().get(1)))));
    equal("4", sync.current(WRITE, local, LOCAL).snapshotVersion());
    System.out.println("PASS CSV = XLSX, concurrent confirmations, rename + 2 retained, reuse rejected");

    var preview = sync.preview(WRITE, hybrid, Method.HTTP, full);
    equal(6, preview.rows().size());
    var duplicate = new ExternalCatalog(URI.create(config.getProperty("duplicate")));
    equal(full.entries(), duplicate.fetch(remote, () -> token).entries());
    for (var mode : List.of("gap", "unavailable")) {
      var broken = new ExternalCatalog(URI.create(config.getProperty(mode)));
      reject(mode.equals("gap") ? "PAGE_GAP" : "SOURCE_UNAVAILABLE",
          () -> sync.preview(WRITE, hybrid, Method.HTTP, broken.fetch(remote, () -> token)));
    }
    equal(preview, sync.current(WRITE, hybrid, Optional.of(full)));
    var external = mapping(preview, "http-");
    var collision = mapping(preview, "http-");
    collision.get(new Identity("D002")).put("properties.p_in", new Identity("http-D001-inlet"));
    reject("ACQUISITION_POINT_CONFLICT",
        () -> sync.confirm(WRITE, hybrid, full.version(), Optional.of(full), collision));
    reject("STREAM_REVISION_CONFLICT", () -> catalog.points(WRITE, hybrid));
    var current = Optional.of(peer.fetch(remote, () -> token));
    var confirmed = sync.confirm(WRITE, hybrid, full.version(), current, external);
    equal(confirmed, sync.confirm(WRITE, hybrid, full.version(), current, external));
    var empty = new ExternalCatalog(URI.create(config.getProperty("empty"))).fetch(remote, () -> token);
    reject("SNAPSHOT_CHANGED", () -> sync.confirm(WRITE, hybrid, full.version(), Optional.of(empty), external));
    var retained = sync.preview(WRITE, hybrid, Method.HTTP, empty);
    equal(6, retained.rows().size());
    equal(true, retained.rows().stream().allMatch(row -> row.state() == State.RETAIN));
    sync.confirm(WRITE, hybrid, empty.version(), Optional.of(empty), Map.of());
    equal(6, catalog.points(WRITE, hybrid).size());
    System.out.println("PASS HTTP complete / duplicate / gap / 503 / empty, 6 retained");
    if (config.containsKey("topic")) discovery(config, local, catalog);
  }
}
