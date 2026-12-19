package io.gewu.platform.verification;

import static io.gewu.platform.verification.GroupTemperatureReplay.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.verification.GroupTemperatureReference.Scenarios;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;

/** 显式选择的本机命令。常规 verify 不访问 Kafka，也不会启动常驻目标。 */
class GroupTemperatureToolIT {
  static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

  @Test
  void run() throws Exception {
    String command = Objects.requireNonNull(System.getProperty("group.command"), "缺少 group.command");
    var run = Path.of(Objects.requireNonNull(System.getProperty("group.run"), "缺少 group.run")).toAbsolutePath();
    if (command.equals("exercise")) {
      Files.createDirectory(run);
      verifyIdenticalPayload(run);
      for (var branch : JSON.readValue(resource("scenarios.json"), Scenarios.class).branches()) {
        var replay = new GroupTemperatureReplay(branch.name());
        var directory = Files.createDirectory(run.resolve(branch.name()));
        send(replay, directory);
        try (var pair = new Pair(directory)) {
          pair.start(replay);
          pair.exercise(replay, replay.positions(directory), "TOOL_KAFKA");
        }
      }
      return;
    }
    if (command.equals("send")) {
      var replay = new GroupTemperatureReplay(System.getProperty("group.branch", "normal"));
      send(replay, Files.createDirectory(run));
      return;
    }

    var replay = new GroupTemperatureReplay(Files.readString(run.resolve("branch")));
    var positions = replay.positions(run);
    switch (command) {
      case "targets" -> {
        try (var pair = new Pair(run)) {
          pair.start(replay);
          Files.writeString(run.resolve("ready"), "EXTERNAL", StandardOpenOption.CREATE_NEW);
          while (!Files.exists(run.resolve("stop"))) {
            assertTrue(pair.owned.stream().allMatch(Process::isAlive), "目标进程退出");
            Thread.sleep(250);
          }
        }
      }
      case "resume" -> new ReceiptProbe(HTTP, run.resolve("A"), "A").resume();
      case "check" -> {
        assertEquals("EXTERNAL", Files.readString(run.resolve("ready")));
        var report = GroupTemperatureReport.check(HTTP, run, replay, positions, "EXTERNAL");
        assertNull(report.firstDifference(), report.firstDifference());
      }
      default -> throw new IllegalArgumentException(command);
    }
  }

  /** 单独建主题复发完全相同的字节，不在七个基线分支中偷偷增加输入。 */
  private static void verifyIdenticalPayload(Path run) throws Exception {
    var payload = new GroupTemperatureReplay("replay").raw.get(103).getBytes(StandardCharsets.UTF_8);
    int partition = Integer.parseInt(System.getProperty("group.partition", "0"));
    try (var kafka = new KafkaRunFixture(Objects.requireNonNull(System.getProperty("group.broker")), partition + 1)) {
      var original = kafka.sendRaw(partition, payload);
      assertArrayEquals(payload, kafka.reread(original));
      var again = kafka.sendRaw(partition, payload);
      assertEquals(original.topicId(), again.topicId());
      assertEquals(original.offset() + 1, again.offset());
      assertArrayEquals(payload, kafka.reread(again));
      Files.write(run.resolve("identical-payload.jsonl"), List.of(
          JSON.writeValueAsString(new Arrival(103, "SEND", original)),
          JSON.writeValueAsString(new Arrival(103, "REREAD", original)),
          JSON.writeValueAsString(new Arrival(103, "RESEND", again))));
    }
  }

  private static void send(GroupTemperatureReplay replay, Path run) throws Exception {
    replay.send(run, Objects.requireNonNull(System.getProperty("group.broker"), "缺少 group.broker"),
        Integer.parseInt(System.getProperty("group.partition", "0")),
        Integer.parseInt(System.getProperty("group.rate", "10")));
    Files.writeString(run.resolve("expected.json"),
        JSON.writerWithDefaultPrettyPrinter().writeValueAsString(replay.expected(replay.positions(run))));
  }

  static final class Pair implements AutoCloseable {
    final Path run;
    final List<Process> owned = new ArrayList<>();
    final Map<String, ReceiptProbe> probes = new LinkedHashMap<>();
    final Map<String, ReceiptTargetFixture> fixtures = new LinkedHashMap<>();

    Pair(Path run) {
      this.run = run;
    }

    void start(GroupTemperatureReplay replay) throws Exception {
      for (var name : TARGETS) {
        var directory = Files.createDirectory(run.resolve(name));
        int fault = name.equals("A") ? Objects.requireNonNullElse(replay.branch.loseAckOnDelivery(), 0) : 0;
        fixtures.put(name, new ReceiptTargetFixture(HTTP, directory, directory, owned, name, fault));
        probes.put(name, new ReceiptProbe(HTTP, directory, name));
      }
    }

    void exercise(GroupTemperatureReplay replay, Map<Integer, KafkaRunFixture.RawPosition> positions,
        String mode) throws Exception {
      int ordinal = 0;
      for (var effect : replay.simulated(positions)) {
        var probe = probes.get(effect.target());
        if (effect.target().equals("A") && Objects.equals(++ordinal, replay.branch.loseAckOnDelivery())) {
          // 断连本身不证明故障命中。必须同时观察原身份落地、查询受阻、另一端可用和重启后查证成功。
          assertThrows(IOException.class, () -> probe.put(effect));
          assertEquals(effect.payload(), fixtures.get("A").applied(effect.id()));
          assertEquals("BLOCKED", probe.lookup(effect.id(), effect.payload()));
          assertEquals("ABSENT", probes.get("B").lookup(effect.id(), null));
          var blocked = GroupTemperatureReport.check(HTTP, run, replay, positions, mode);
          assertEquals(1, blocked.targets().get(0).pending());
          assertEquals("A #" + ordinal + " BLOCKED", blocked.firstDifference());
          Files.move(run.resolve("report.json"), run.resolve("blocked-report.json"));
          var fixture = fixtures.get("A");
          fixture.stopForFailure();
          fixture.start();
          assertEquals("BLOCKED", probe.lookup(effect.id(), effect.payload()));
          probe.resume();
          assertEquals("CONFIRMED", probe.lookup(effect.id(), effect.payload()));
        } else {
          assertTrue(probe.validReceipt(probe.put(effect), effect.id(), effect.payload()));
        }
      }
      var report = GroupTemperatureReport.check(HTTP, run, replay, positions, mode);
      assertNull(report.firstDifference(), report.firstDifference());
      for (var target : report.targets()) {
        assertEquals(target.applied(), target.attempts(), "丢回执后应查证原身份，不能再次生产");
        assertEquals(0, target.pending());
      }
    }

    @Override
    public void close() throws Exception {
      for (var process : owned) PreviewApplicationsIT.stop(process);
      for (var name : fixtures.keySet()) {
        Files.deleteIfExists(run.resolve(name).resolve("effect-target-private.properties"));
      }
    }
  }
}
