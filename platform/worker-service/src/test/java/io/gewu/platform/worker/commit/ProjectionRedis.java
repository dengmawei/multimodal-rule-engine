package io.gewu.platform.worker.commit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import redis.clients.jedis.*;

/** 仅显式联验启动。每次使用独立回环端口、目录和随机口令，停机丢弃全部临时数据。 */
final class ProjectionRedis implements AutoCloseable {
  private final Path executable = Path.of(Objects.requireNonNull(System.getenv("GEWU_TEST_REDIS_SERVER")));
  private final Path root = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "mirror-");
  private final Path config = root.resolve("redis.conf");
  final int port;
  final UnifiedJedis client;
  private Process server;

  ProjectionRedis() throws IOException {
    try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = socket.getLocalPort();
    }
    var secret = UUID.randomUUID().toString();
    var settings = DefaultJedisClientConfig.builder().password(secret).timeoutMillis(1500).build();
    client = new UnifiedJedis(new HostAndPort("127.0.0.1", port), settings);
    Files.writeString(config, "bind 127.0.0.1\nport " + port + "\nsave \"\"\nappendonly no\nrequirepass " + secret + "\n");
  }

  void start() throws IOException {
    server = new ProcessBuilder(executable.toString(), "redis.conf").directory(root.toFile())
        .redirectErrorStream(true).redirectOutput(root.resolve("redis.log").toFile()).start();
    await().atMost(20, SECONDS).ignoreExceptions().until(() -> server.isAlive() && client.ping().equals("PONG"));
  }

  void disconnect() throws InterruptedException {
    if (server != null) assertTrue(server.destroyForcibly().waitFor(10, SECONDS));
  }

  @Override public void close() throws Exception {
    try {
      disconnect();
    } finally {
      client.close();
      Files.deleteIfExists(config);
    }
  }
}
