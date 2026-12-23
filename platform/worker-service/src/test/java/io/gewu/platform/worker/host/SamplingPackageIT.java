package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 先运行包服务的 SamplingPackageTest。只加载本轮受控验证通过的精确包，使用 Worker 真实状态句柄。 */
class SamplingPackageIT {
  private static final Path MATERIAL = Path.of("../package-service/target/sampling-package");
  private static final Path EVENTS = Path.of("../execution-plan/src/test/resources/sampling/v1");
  private static final TimestampValue NOW = new TimestampValue(0, 0);
  private static final TextValue PUMP = new TextValue("P001");

  @Test void dispatchOnlyCompleteGroupsAndDiscardFailedRound(@TempDir Path root) throws Exception {
    withRunner(root, (runner, operator, context) -> {
      try (var scope = new PluginInvocationScope(operator.getClass().getClassLoader())) {
        verifyGroups(runner, operator, context);
      }
    });
  }

  interface Scenario {
    void run(SamplingGroupRunner runner, Operator operator, OperatorExecutionContext context) throws Exception;
  }

  static void withRunner(Path root, Scenario scenario) throws Exception {
    var archive = MATERIAL.resolve("pressure.zip");
    var node = ResolvedNodeJson.read(Files.readString(MATERIAL.resolve("node.json")));
    assertEquals(node.packageDigest(), PackageDigest.ofBytes(Files.readAllBytes(archive)));
    assertEquals(Files.readString(MATERIAL.resolve("sdk.txt")), LocalSdkBinding.fingerprint(root).value());

    try (var zip = new ZipFile(archive.toFile());
         var resources = new PassiveOperatorLoader.OwnedPreparation(Files.createDirectory(root.resolve("sample")))) {
      var manifest = PassiveOperatorLoader.manifest(zip);
      assertEquals("pressure-sample", manifest.packageId());
      assertEquals("1.0.0", manifest.packageVersion());
      var factory = PassiveOperatorLoader.factory(zip, manifest.backend(), resources);
      var context = new OperatorExecutionContext(new Identity("run"), node);
      var loader = factory.getClass().getClassLoader();
      Operator operator;
      try (var scope = new PluginInvocationScope(loader)) {
        operator = factory.create(node, context);
        operator.open();
      }
      // 日志和执行池由宿主创建，算子调用时再由 runner 进入插件加载器。
      try {
        var runner = new SamplingGroupRunner(manifest, node, context, operator, Map.of("reading", reading()));
        scenario.run(runner, operator, context);
      } finally {
        try (var scope = new PluginInvocationScope(loader)) {
          operator.close();
        }
      }
    }
  }

  private void verifyGroups(SamplingGroupRunner runner, Operator operator, OperatorExecutionContext context)
      throws Exception {
    var codec = new SamplingEventJsonCodec();
    var waiting = codec.readEvent(Files.readString(EVENTS.resolve("event-1.json")));
    var complete = codec.readEvent(Files.readString(EVENTS.resolve("event-2.json")));
    var inlet = input("e10", "inlet", "0.30");
    var outlet = input("e11", "outlet", "1.00");
    var pair = List.of(inlet, outlet);

    assertThrows(UnsupportedOperationException.class, () -> operator.onEvent(inlet, (id, value) -> fail()));
    assertEquals("SAMPLING_GROUP_INCOMPLETE", assertThrows(IllegalArgumentException.class,
        () -> runner.invoke(waiting, List.of(inlet), NOW, Optional.empty())).getMessage());
    assertEquals("SAMPLING_DUPLICATE_INPUT", assertThrows(IllegalArgumentException.class,
        () -> runner.invoke(complete, List.of(inlet, inlet), NOW, Optional.empty())).getMessage());

    var candidate = runner.invoke(complete, pair, NOW, Optional.empty());
    var reference = codec.readReceipt(Files.readString(EVENTS.resolve("receipt-2.json")));
    assertEquals(reference.sampleGroupId(), candidate.groupId());
    var before = candidate.state();
    assertEquals("1", before.values().get("groups"));
    assertEquals(List.of("difference", "paired"), candidate.outputs().stream()
        .map(SamplingGroupRunner.Emission::portId).toList());
    var row = candidate.outputs().get(0).value();
    assertEquals(PUMP, row.entityKey());
    assertEquals(new DecimalValue(new BigDecimal("0.70")), row.payload().field("delta").value());
    var collection = candidate.outputs().get(1).value();
    assertEquals(new ListValue(List.of(inlet.event().payload(), outlet.event().payload())),
        collection.payload().field("members").value());

    // 第三键及过长键分别触发条数与字节上限。失败前写入的 VALUE 也不能进入下一轮。
    var third = input("e12", "third", "0.50");
    assertEquals("WORKER_MAP_ENTRIES_EXCEEDED", assertThrows(IllegalStateException.class,
        () -> runner.invoke(complete, List.of(third), NOW, Optional.of(before))).getMessage());
    var large = input("e13", "x".repeat(300), "0.50");
    assertEquals("WORKER_MAP_BYTES_EXCEEDED", assertThrows(IllegalStateException.class,
        () -> runner.invoke(complete, List.of(large), NOW, Optional.empty())).getMessage());
    var other = new SamplingGroupRunner.Snapshot(before.run(), before.nodeId(), before.digest(),
        new Identity("P002"), before.values());
    assertEquals("SAMPLING_SNAPSHOT_MISMATCH", assertThrows(IllegalArgumentException.class,
        () -> runner.invoke(complete, pair, NOW, Optional.of(other))).getMessage());
    assertThrows(IllegalStateException.class, context::current);
    assertEquals("1", before.values().get("groups"));

    // 保持同一冻结策略，两个新位置再次报告同值。不同组的提交不能按数值去重。
    var next = complete.reports().stream().map(previous -> {
      var source = previous.position();
      var position = new DataStreamContract.RecordPosition(source.stream(), source.partition(), source.position() + 100);
      return new SamplingEvent.Report(position, previous.deviceId(), previous.timestampMillis(),
          previous.points(), previous.payloadDigest());
    }).toList();
    var report = new SamplingEvent(1, complete.rule(), next);
    var resumed = runner.invoke(report, List.of(input("e110", "inlet", "0.30"), input("e111", "outlet", "1.00")),
        NOW, Optional.of(before));
    assertNotEquals(candidate.groupId(), resumed.groupId());
    assertEquals("2", resumed.state().values().get("groups"));
    assertEquals(candidate.outputs(), resumed.outputs());

    var corrupted = new SamplingGroupRunner.Snapshot(before.run(), before.nodeId(), before.digest(),
        before.subject(), Map.of("latest", "x".repeat(257)));
    assertEquals("WORKER_MAP_BYTES_EXCEEDED", assertThrows(IllegalStateException.class,
        () -> runner.invoke(complete, pair, NOW, Optional.of(corrupted))).getMessage());
  }

  private static EventContract reading() {
    return new EventContract(new Identity("reading"), Set.of("INPUT"), Map.of(
        "point", new EventContract.Field(ValueType.Primitive.STRING, true, null, null),
        "pressure", new EventContract.Field(new ValueType.DecimalType(8, 2), true, "MPa", null)),
        new EventContract.KeySemantics("pump", List.of("entityKey"), new Identity("text")),
        new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME, "eventTime", 1_000_000, Map.of()),
        new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND), List.of(), false),
        Set.of("ORIGINAL_VALID"));
  }

  static InputEvent input(String eventId, String point, String pressure) {
    var payload = new ObjectValue(Map.of("point", new TextValue(point), "pressure", new DecimalValue(new BigDecimal(pressure))));
    var value = new OutputRecord("INPUT", PUMP, NOW, payload,
        new Quality(Set.of("ORIGINAL_VALID"), null, List.of()), new RecordChange.Append());
    return new InputEvent("reading", new EventRecord(new Identity(eventId), value, Map.of()));
  }
}
