package io.gewu.platform.worker.ingress;

import static io.gewu.platform.worker.ingress.KafkaPointReaderIT.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.worker.ingress.KafkaStageWorker.*;
import io.gewu.platform.worker.ingress.PointHandoff.Stage;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 在独立进程停止前不调用 close。重开只使用原计划、运行目录及 Kafka，不能复用路由会话。 */
final class StageInterruption {
  private static final Duration POLL = Duration.ofMillis(250);
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Path CURVE = Path.of("target/stage-queue.csv");

  private static Run run(Path directory, Stage cut) {
    return new Run(new Identity("restart-" + cut), directory, STARTS, 4096);
  }

  public static void main(String[] args) throws Exception {
    var cut = Stage.valueOf(args[0]);
    var directory = Path.of(args[1]);
    var worker = new KafkaStageWorker(settings(), args[2], plan(new Identity(args[3])),
        SCOPE, run(directory, cut), true);
    long deadline = System.nanoTime() + SECONDS.toNanos(25);
    while (System.nanoTime() < deadline) {
      var status = worker.advance(SCOPE, POLL, false);
      if (status.stage() != cut) continue;
      assertEquals("0/1", position(status.pending().source()));
      Files.writeString(directory.resolve("cut.json"), JSON.writeValueAsString(status));
      Runtime.getRuntime().halt(73);
    }
    fail("未到达交接点");
  }

  private static Status interrupt(Path directory, Stage cut, String topic, Identity origin) throws Exception {
    var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var args = directory.resolve("java.args");
    Files.writeString(args, "-cp \"" + classpath.replace('\\', '/') + "\"");
    var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "@" + args, StageInterruption.class.getName(), cut.name(), directory.toString(), topic, origin.value())
        .redirectErrorStream(true).redirectOutput(directory.resolve("child.log").toFile()).start();
    try {
      assertTrue(child.waitFor(40, SECONDS));
      assertEquals(73, child.exitValue(), directory.resolve("child.log").toString());
    } finally {
      if (child.isAlive()) child.destroyForcibly().waitFor();
    }
    return JSON.readValue(Files.readString(directory.resolve("cut.json")), Status.class);
  }

  static void verify(String topic, Identity origin, List<PointRouter.Step> expected) throws Exception {
    var report = new ArrayList<Object>();
    var rows = new ArrayList<String>();
    rows.add("cut,event,stage,source,queued,buffered,stop,waitMicros,next0,next1,next2,assocG1,assocG2,meanG1,meanG2");
    for (var cut : List.of(Stage.ASSOCIATE, Stage.MEAN)) {
      var directory = Files.createTempDirectory(Path.of("target"), "stage-");
      var plan = plan(origin);
      var run = run(directory, cut);
      var actual = new ArrayList<PointRouter.Step>();
      try (var worker = new KafkaStageWorker(settings(), topic, plan, SCOPE, run, false)) {
        collect(worker, cut, rows, actual, 3);
      }

      var before = interrupt(directory, cut, topic, origin);
      sample(rows, cut, "halt", before);
      assertEquals(cut, before.stage());
      assertEquals(Map.of(0, 2L, 1, 1L, 2, 1L), before.next());
      assertEquals(Map.of(0, 8L, 1, 3L, 2, 5L), before.ends());
      long sequence = cut == Stage.ASSOCIATE ? 2 : 3;
      assertEquals(Map.of("G1", sequence, "G2", sequence), before.associate());
      assertEquals(Map.of("G1", 1L, "G2", 1L), before.mean());

      try (var worker = new KafkaStageWorker(settings(), topic, plan, SCOPE, run, true)) {
        var after = worker.status(SCOPE);
        sample(rows, cut, "resume", after);
        assertEquals(before.pending(), after.pending());
        assertEquals(before.stage(), after.stage());
        assertEquals(before.next(), after.next());
        assertEquals(before.ends(), after.ends());
        assertEquals(before.associate(), after.associate());
        assertEquals(before.mean(), after.mean());
        assertEquals(0, after.buffered());
        assertThrows(SecurityException.class, () -> worker.advance(
            new ReadScope(SCOPE.spaceId(), Set.of(new Identity("G1"))), POLL, true));

        collect(worker, cut, rows, actual, expected.size());
        assertEquals(expected, actual);
        var end = worker.status(SCOPE);
        assertEquals(Map.of(0, 8L, 1, 3L, 2, 5L), end.next());
        assertEquals(Map.of("G1", 10L, "G2", 13L), end.associate());
        assertEquals(Map.of("G1", 8L, "G2", 12L), end.mean());
        assertTrue(end.ends().isEmpty());
        assertEquals(0, end.queued() + end.buffered());
        assertTrue(end.waitNanos() > 0);
        report.add(Map.of("halt", before, "resume", after, "end", end,
            "G1", trace(actual, new Identity("G1"), new Identity("P102")),
            "G2", trace(actual, new Identity("G2"), new Identity("P103"))));
      }
    }
    Files.write(CURVE, rows);
    Files.writeString(Path.of("target/stage-progress.json"),
        JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
  }

  private static void collect(KafkaStageWorker worker, Stage cut, List<String> rows,
      List<PointRouter.Step> actual, int count) throws Exception {
    long deadline = System.nanoTime() + SECONDS.toNanos(30);
    while (actual.size() < count && System.nanoTime() < deadline) {
      var status = worker.status(SCOPE);
      if (status.stage() == Stage.MEAN) {
        for (int i = 0; i < 3; i++) {
          var held = worker.advance(SCOPE, POLL, false);
          sample(rows, cut, "hold", held);
          assertEquals(Stop.MEAN_THROTTLED, held.stop());
          assertEquals(status.pending(), held.pending());
          assertEquals(status.next(), held.next());
          assertEquals(status.buffered(), held.buffered());
          assertEquals(status.associate(), held.associate());
          assertEquals(status.mean(), held.mean());
          Thread.sleep(10);
        }
      }

      var next = worker.advance(SCOPE, POLL, true);
      sample(rows, cut, "advance", next);
      if (next.stage() == Stage.OUTPUT) {
        if (status.stage() == Stage.MEAN) assertTrue(next.waitNanos() > status.waitNanos());
        else assertTrue(next.output().groups().stream().allMatch(group -> group.mean().isEmpty()));
        assertEquals(next, worker.advance(SCOPE, POLL, true));
        actual.add(next.output());
        worker.acknowledge(SCOPE, next.pending());
        sample(rows, cut, "ack", worker.status(SCOPE));
      }
    }
    assertEquals(count, actual.size());
  }

  private static void sample(List<String> rows, Stage cut, String event, Status s) {
    assertEquals(s.stage() == Stage.INPUT ? 0 : 1, s.queued());
    assertTrue(s.buffered() + s.queued() <= STARTS.size());
    rows.add(String.join(",", cut.name(), event, s.stage().name(),
        s.pending() == null ? "" : position(s.pending().source()),
        "" + s.queued(), "" + s.buffered(), s.stop().name(), "" + s.waitNanos() / 1000,
        "" + s.next().get(0), "" + s.next().get(1), "" + s.next().get(2),
        "" + s.associate().getOrDefault("G1", 0L), "" + s.associate().getOrDefault("G2", 0L),
        "" + s.mean().getOrDefault("G1", 0L), "" + s.mean().getOrDefault("G2", 0L)));
  }
}
