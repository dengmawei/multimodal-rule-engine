package io.gewu.platform.verification;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.verification.GroupTemperatureReference.*;
import io.gewu.platform.verification.KafkaRunFixture.RawPosition;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

/** 回放清单只记录来源事实。目标业务身份由来源实例、位置和目标共同确定。 */
final class GroupTemperatureReplay {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final List<String> TARGETS = List.of("A", "B");
  record Arrival(int alias, String action, RawPosition source) {}
  record Effect(int alias, String target, String id, String payload) {}

  final Branch branch;
  final Map<Integer, String> raw = new LinkedHashMap<>();
  private final Map<Integer, Sample> samples = new HashMap<>();

  GroupTemperatureReplay(String name) throws IOException {
    var scenarios = JSON.readValue(resource("scenarios.json"), Scenarios.class);
    branch = scenarios.branches().stream().filter(b -> b.name().equals(name)).findFirst().orElseThrow();
    var lines = resource("readings.jsonl").lines().toList();
    assertEquals(scenarios.positionByLine().size(), lines.size());
    for (int i = 0; i < lines.size(); i++) {
      int alias = scenarios.positionByLine().get(i);
      assertNull(raw.put(alias, lines.get(i)));
      samples.put(alias, JSON.readValue(lines.get(i), Sample.class));
    }
  }

  static String resource(String name) throws IOException {
    try (var in = GroupTemperatureReplay.class.getResourceAsStream("/group-temperature/v1/" + name)) {
      return new String(Objects.requireNonNull(in, name).readAllBytes(), UTF_8);
    }
  }

  void send(Path run, String broker, int partition, int rate) throws Exception {
    if (rate <= 0 || partition < 0 || partition > 1) throw new IllegalArgumentException("速率或分区无效");
    var file = Files.createFile(run.resolve("positions.jsonl"));
    var sent = new HashMap<Integer, RawPosition>();
    long next = System.nanoTime();
    try (var kafka = new KafkaRunFixture(broker, partition + 1)) {
      for (int alias : branch.arrivals()) {
        var payload = raw.get(alias).getBytes(UTF_8);
        var source = sent.get(alias);
        boolean produce = source == null;
        if (produce) {
          long wait = next - System.nanoTime();
          if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
          source = kafka.sendRaw(partition, payload);
          next = System.nanoTime() + TimeUnit.SECONDS.toNanos(1) / rate;
          sent.put(alias, source);
        }
        // 重读不产生新的发送确认时间，也不把别名写入业务消息。
        var row = new Arrival(alias, produce ? "SEND" : "REREAD", source);
        Files.writeString(file, JSON.writeValueAsString(row) + "\n", StandardOpenOption.APPEND);
        if (!produce) assertArrayEquals(payload, kafka.reread(source), "原位置重读失败 " + alias);
      }
      // 普通回读放在发报结束后，避免消费者初始化影响发送节奏。
      for (var record : sent.entrySet()) {
        assertArrayEquals(raw.get(record.getKey()).getBytes(UTF_8), kafka.reread(record.getValue()),
            "原始报文不匹配 " + record.getKey());
      }
    }
    Files.writeString(run.resolve("branch"), branch.name(), StandardOpenOption.CREATE_NEW);
  }

  Map<Integer, RawPosition> positions(Path run) throws IOException {
    var lines = Files.readAllLines(run.resolve("positions.jsonl"));
    assertEquals(branch.arrivals().size(), lines.size(), "回放未完成");
    var map = new LinkedHashMap<Integer, RawPosition>();
    RawPosition first = null;
    for (int i = 0; i < lines.size(); i++) {
      var row = JSON.readValue(lines.get(i), Arrival.class);
      assertEquals(branch.arrivals().get(i), row.alias());
      var p = row.source();
      if (first == null) first = p;
      assertEquals(first.clusterId(), p.clusterId());
      assertEquals(first.topicId(), p.topicId());
      assertEquals(first.topic(), p.topic());
      assertEquals(first.partition(), p.partition());
      assertTrue(p.acknowledgedAtMillis() > 0);
      var prior = map.putIfAbsent(row.alias(), p);
      if (prior == null) {
        assertEquals("SEND", row.action());
        assertEquals(map.size() - 1L, p.offset(), "独占新主题的连续位点");
      } else {
        assertEquals("REREAD", row.action());
        assertEquals(prior, p, "重读改变了原记录身份");
      }
    }
    return map;
  }

  /** 独立工具的模拟发送方使用复算值。对账只读取已冻结的逐步预期表。 */
  List<Effect> simulated(Map<Integer, RawPosition> positions) throws IOException {
    var assets = JSON.readValue(resource("assets.json"), Assets.class);
    var result = new ArrayList<Effect>();
    for (var step : GroupTemperatureReference.calculate(assets, samples, branch)) {
      for (var value : step.effects()) {
        result.add(effect(positions, step.position(), step.version(), value));
      }
    }
    return result;
  }

  List<Effect> expected(Map<Integer, RawPosition> positions) throws IOException {
    var result = new ArrayList<Effect>();
    for (var line : resource("expected.csv").lines().toList()) {
      var cells = line.split(",");
      if (!cells[0].equals(branch.name()) || cells[8].equals("-")) continue;
      for (var value : cells[8].split("\\|")) {
        result.add(effect(positions, Integer.parseInt(cells[1]), cells[2], value));
      }
    }
    assertFalse(result.isEmpty());
    return result;
  }

  private static Effect effect(Map<Integer, RawPosition> positions, int alias, String version, String value) {
    var p = Objects.requireNonNull(positions.get(alias));
    var parts = value.split("=");
    String key = String.join("\n", "G1", parts[0], p.clusterId(), p.topicId(),
        Integer.toString(p.partition()), Long.toString(p.offset()));
    String payload = "{\"groupId\":\"G1\",\"version\":\"" + version + "\",\"celsius\":" + parts[1] + "}";
    return new Effect(alias, parts[0], "effect-" + hash(key), payload);
  }

  static String hash(String text) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
