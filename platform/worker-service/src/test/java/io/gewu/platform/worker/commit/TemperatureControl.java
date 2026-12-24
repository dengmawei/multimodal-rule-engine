package io.gewu.platform.worker.commit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;

/** 与 Worker 并行运行正式控制制品。故意保留旧开关，以 Spring 条件报告和 JVM 线程核对隔离。 */
final class TemperatureControl implements AutoCloseable {
  private final Path log;
  private final Process process;

  TemperatureControl(Path root, String broker, String topic) throws IOException {
    log = root.resolve("control.log");
    var jar = Path.of("../control-service/target/control-service-0.1.0-SNAPSHOT.jar").toAbsolutePath();
    assertTrue(Files.isRegularFile(jar));
    process = new ProcessBuilder(JournalBroker.javaPath(), "-Xmx256m", "-Dfile.encoding=UTF-8",
        "-jar", jar.toString(), "--debug", "--server.address=127.0.0.1", "--server.port=0",
        "--gewu.kafka-source.bootstrap-servers=" + broker, "--gewu.kafka-source.topic=" + topic,
        "--gewu.run-start.point-lifecycle-enabled=true", "--gewu.run-start.point-execution-owner=worker")
        .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
  }

  void ready() {
    await().atMost(60, SECONDS).until(() -> !process.isAlive()
        || Files.readString(log).contains("Started ControlServiceApplication"));
    assertTrue(process.isAlive(), () -> "Control process exited, see " + log);
  }

  List<String> verify() throws Exception {
    var lines = Files.readAllLines(log);
    var report = new java.util.ArrayList<String>();
    for (var entry : List.of("PointLifecycleConfiguration", "PointLifecycleController")) {
      var reason = lines.stream().dropWhile(line -> !line.trim().equals(entry + ":"))
          .limit(5).filter(line -> line.contains("point-execution-owner") && line.contains("different value"))
          .findFirst().orElseThrow(() -> new AssertionError("Missing exclusion for " + entry));
      report.add(entry + " " + reason.trim());
    }
    var dump = log.resolveSibling("threads.txt");
    var command = Path.of(System.getProperty("java.home"), "bin", "jcmd").toString();
    var check = new ProcessBuilder(command, Long.toString(process.pid()), "Thread.print")
        .redirectErrorStream(true).redirectOutput(dump.toFile()).start();
    assertTrue(check.waitFor(20, SECONDS));
    assertEquals(0, check.exitValue());
    var threads = Files.readString(dump);
    assertFalse(threads.contains("PointSessions"));
    assertFalse(threads.contains("kafka-consumer"));
    assertFalse(threads.contains("kafka-producer"));
    assertTrue(process.isAlive());
    report.add("controlPid=" + process.pid() + " PointSessions/Kafka consumer/producer threads=0");
    return report;
  }

  @Override public void close() throws InterruptedException {
    process.destroy();
    if (!process.waitFor(10, SECONDS)) assertTrue(process.destroyForcibly().waitFor(10, SECONDS));
  }
}
