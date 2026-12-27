package io.gewu.platform.worker.commit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import org.apache.kafka.common.Uuid;

/** 仅由显式 IT 启动。独立回环端口、临时数据卷与集群，不接收共享 broker 地址。 */
final class JournalBroker implements AutoCloseable {
  private final Path root;
  private final String classpath;
  final String clusterId = Uuid.randomUuid().toString();
  final int port;
  final int controller;
  private Process server;

  JournalBroker() throws IOException {
    var libs = Path.of(Objects.requireNonNull(System.getenv("GEWU_JOURNAL_KAFKA_LIBS"))).toAbsolutePath();
    assertTrue(Files.isRegularFile(libs.resolve("kafka_2.13-4.1.2.jar")));
    classpath = libs + "/*";
    root = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "journal-");
    try (var broker = bind(); var quorum = bind()) {
      port = broker.getLocalPort();
      controller = quorum.getLocalPort();
    }
  }

  private static ServerSocket bind() throws IOException {
    return new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
  }

  static String javaPath() {
    return Path.of(System.getProperty("java.home"), "bin", "java").toString();
  }

  void start() throws Exception {
    start(null);
  }

  /** 仅容量演练显式给出事务状态段大小。普通 IT 沿用 Kafka 自身默认配置。 */
  void start(Integer transactionSegmentBytes) throws Exception {
    Files.writeString(root.resolve("broker.properties"), """
        process.roles=broker,controller
        node.id=1
        controller.quorum.bootstrap.servers=127.0.0.1:%2$d
        listeners=PLAINTEXT://127.0.0.1:%1$d,CONTROLLER://127.0.0.1:%2$d
        advertised.listeners=PLAINTEXT://127.0.0.1:%1$d
        controller.listener.names=CONTROLLER
        listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
        inter.broker.listener.name=PLAINTEXT
        log.dirs=data
        num.partitions=1
        offsets.topic.replication.factor=1
        transaction.state.log.num.partitions=2
        transaction.state.log.replication.factor=1
        transaction.state.log.min.isr=1
        auto.create.topics.enable=false
        delete.topic.enable=false
        """.formatted(port, controller));
    if (transactionSegmentBytes != null) {
      Files.writeString(root.resolve("broker.properties"),
          "transaction.state.log.segment.bytes=" + transactionSegmentBytes + "\n", StandardOpenOption.APPEND);
    }
    var format = run("format", "-Xmx192m", "-cp", classpath, "kafka.tools.StorageTool", "format",
        "--standalone", "-t", clusterId, "-c", "broker.properties");
    assertEquals(0, waitFor(format));
    server = run("broker", "-Xmx384m", "-cp", classpath, "kafka.Kafka", "broker.properties");
    long deadline = System.nanoTime() + SECONDS.toNanos(45);
    while (server.isAlive() && System.nanoTime() < deadline) {
      try (var probe = new Socket("127.0.0.1", port)) {
        return;
      } catch (ConnectException retry) {
        Thread.sleep(150);
      }
    }
    fail("Broker unavailable, see " + root);
  }

  int crashWriter(KafkaBatchLog.Binding binding) throws Exception {
    return crashWriter(binding, KafkaBatchLogIT.class, List.of());
  }

  int crashWriter(KafkaBatchLog.Binding binding, Class<?> writer, List<String> extra) throws Exception {
    String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    Files.writeString(root.resolve("worker.args"), "-cp \"" + cp.replace('\\', '/') + "\"");
    var args = new ArrayList<>(List.of("@worker.args", writer.getName(), Integer.toString(port),
        clusterId, binding.topicId().toString(), binding.log().topic()));
    args.addAll(extra);
    return waitFor(run("writer", args.toArray(String[]::new)));
  }

  private Process run(String log, String... args) throws IOException {
    var command = new ArrayList<>(List.of(javaPath()));
    command.addAll(List.of(args));
    return new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
        .redirectOutput(root.resolve(log + ".log").toFile()).start();
  }

  private int waitFor(Process process) throws Exception {
    if (!process.waitFor(60, SECONDS)) {
      process.destroyForcibly();
      fail("Child timeout, see " + root);
    }
    return process.exitValue();
  }

  @Override public void close() throws InterruptedException {
    if (server != null) {
      server.destroy();
      if (!server.waitFor(10, SECONDS)) assertTrue(server.destroyForcibly().waitFor(10, SECONDS));
    }
  }
}
