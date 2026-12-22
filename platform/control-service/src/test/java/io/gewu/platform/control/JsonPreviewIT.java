package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.asset.AssetCatalog.Grant;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.control.application.AcquisitionService;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.json.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** 仅由 kafka_json.py 配给临时库和回环来源。交给 Worker 的快照必须经过真实登记和数据库回读。 */
class JsonPreviewIT {
  private static final Identity SPACE = new Identity("plant-a");
  private final Path root = Path.of(System.getenv("JSON_TRIAL"));
  private final String topic = System.getenv("JSON_TOPIC");
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  @Test void sampleAndConfirm() throws Exception {
    var props = new Properties();
    try (var input = Files.newInputStream(root.resolve("asset.properties"))) {
      props.load(input);
    }
    var config = new Properties();
    config.setProperty("bootstrap.servers", "127.0.0.1:" + Integer.parseInt(System.getenv("POINT_KAFKA_PORT")));
    config.setProperty("group.id", topic);
    config.setProperty("enable.auto.commit", "true");
    var source = new KafkaAcquisitionSource(config, Set.of(topic));
    try (var pool = ControlPersistence.dataSource(props)) {
      var catalog = new AssetCatalog(pool);
      var service = new AcquisitionService(SPACE, (token, space, write) -> {
        throw new AssertionError("使用测试宿主已授权的范围");
      }, source, catalog);
      var fixtures = List.of("v1/local", "v1/hybrid", "v2/single", "v2/multi");
      for (int p = 0; p < fixtures.size(); p++) {
        var dir = Path.of("../contract-json/src/test/resources/source-catalog").resolve(fixtures.get(p));
        var original = codec.readStream(Files.readString(dir.resolve("stream.json")));
        var body = codec.writeStream(original).replace(original.ref().sourceInstanceId().value(),
            System.getenv("JSON_SOURCE"));
        var stream = codec.readStream(body);
        var group = new Identity("group" + p);
        var scope = new ReadScope(SPACE, Set.of(group));
        var reader = new Grant(scope, false, false, true, Long.MAX_VALUE);
        var writer = new Grant(scope, true, true);
        var ref = stream.ref();
        assertEquals(Integer.toString(p + 1), ref.parserRevision().value());
        String actual = service.inspect(reader, topic).sourceInstanceId();
        int partition = p;
        if ("rebuilt".equals(System.getenv("JSON_PHASE"))) {
          assertNotEquals(ref.sourceInstanceId().value(), actual);
          assertEquals("SOURCE_INSTANCE_CHANGED", assertThrows(RunStartException.class,
              () -> service.preview(reader, topic, stream, partition, 1, 1)).code());
          var replacement = codec.readStream(body.replace(ref.sourceInstanceId().value(), actual)
              .replace("\"streamRevision\":\"1\"", "\"streamRevision\":\"2\""));
          var first = service.preview(reader, topic, replacement, p, 0, 1).get(0);
          assertEquals("0", first.position());
          assertEquals(replacement.ref(), first.readings().get(0).source().stream());
          assertEquals("STREAM_NOT_FOUND", assertThrows(IllegalArgumentException.class, () ->
              service.directory(reader, ref.streamId(), new Revision("2"), ref.parserRevision(), null, 10)).getMessage());
          continue;
        }
        assertEquals(ref.sourceInstanceId().value(), actual);
        var rows = service.preview(reader, topic, stream, p, 0, 4);
        assertEquals(rows, service.preview(reader, topic, stream, p, 0, 4));
        assertEquals(List.of("0", "1", "2", "3"), rows.stream().map(AcquisitionService.Preview::position).toList());
        assertEquals(Files.readString(dir.resolve("message.json")).strip(), rows.get(0).rawJson());
        var expected = List.of(List.of(.40, 1.10), List.of(.50, 1.38), List.of(.40), List.of(.50, 1.38));
        assertEquals(expected.get(p), rows.get(0).readings().stream()
            .map(r -> ((PublicValue.Float64Value) r.value()).value()).toList());
        assertEquals("D002", rows.get(1).readings().get(0).deviceId().value());
        assertEquals(List.of("/", "/", "/value", "/data/p_out").get(p), rows.get(2).pointer());
        assertTrue(rows.get(2).readings().isEmpty());
        assertEquals("D001", rows.get(3).readings().get(0).deviceId().value());

        // 候选不写库。只确认 D001，D002 即便成功解析也不能趁同流已有登记而进入绑定。
        assertEquals("STREAM_NOT_FOUND", assertThrows(IllegalArgumentException.class, () ->
            service.directory(reader, ref.streamId(), ref.streamRevision(), ref.parserRevision(), null, 10)).getMessage());
        Map<String, Identity> points = new HashMap<>();
        stream.fields().forEach(f -> points.put(f.fieldPath(), f.pointCode()));
        var batch = Map.of(new Identity("D001"), points);
        assertThrows(SecurityException.class, () -> service.register(reader, topic, stream, batch));
        service.register(writer, topic, stream, batch);
        service.register(writer, topic, stream, batch);
        assertThrows(SecurityException.class, () -> catalog.points(reader, stream));
        var confirmed = service.directory(reader, ref.streamId(), ref.streamRevision(), ref.parserRevision(), null, 10);
        assertEquals(stream, confirmed.stream());
        assertEquals(points.size(), confirmed.points().size());
        assertTrue(confirmed.points().stream().allMatch(point -> point.device().value().equals("D001")));

        if (stream.layout() != null) {
          var changed = codec.readStream(body.replace(stream.layout().timestampPointer(), "/changed"));
          assertEquals("STREAM_REVISION_CONFLICT", assertThrows(IllegalArgumentException.class,
              () -> service.preview(reader, topic, changed, partition, 0, 1)).getMessage());
          assertEquals("STREAM_REVISION_CONFLICT", assertThrows(IllegalArgumentException.class,
              () -> service.register(writer, topic, changed, batch)).getMessage());
        }
        var wrong = codec.readStream(body.replace(ref.sourceInstanceId().value(), "kafka.old.instance"));
        assertEquals("SOURCE_INSTANCE_CHANGED", assertThrows(RunStartException.class,
            () -> service.preview(reader, topic, wrong, partition, 0, 1)).code());
        var field = stream.fields().get(0);
        var template = new TemplatePoint(new Identity("pressure"), field.pointCode(), field.type(), field.unit());
        var asset = new Identity("P001");
        var revision = new Revision("1");
        for (var device : List.of("D002", "D001")) {
          var binding = new Binding(field.pointCode(), new Identity(device), field.fieldPath(),
              new Identity("business"), revision);
          if (device.equals("D002")) {
            assertEquals("UNREGISTERED_BINDING", assertThrows(IllegalArgumentException.class, () ->
                catalog.freeze(writer, group, revision, stream, template, List.of(asset), Map.of(asset, binding)))
                .getMessage());
            continue;
          }
          var frozen = catalog.freeze(writer, group, revision, stream, template, List.of(asset), Map.of(asset, binding));
          var snapshot = catalog.read(scope, frozen);
          assertEquals(stream, snapshot.stream());
          Files.writeString(root.resolve(p + ".snapshot"), new AssetBindingSnapshotJsonCodec().write(snapshot));
          Files.writeString(root.resolve(p + ".digest"), frozen.contentDigest().value());
          Files.write(root.resolve(p + ".preview"), rows.get(0).readings().stream().map(codec::writeReading).toList());
        }
        System.out.printf("preview p=%d revision=%s values=%s error=%s confirmed=D001%n",
            p, ref.parserRevision().value(), rows.get(0).readings().stream().map(r -> r.value()).toList(),
            rows.get(2).pointer());
      }
    }
  }
}
