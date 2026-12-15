package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.naming.NamingService;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Opt-in real server test. Only unique test-owned config/service names are written. */
class NacosApplicationsIT {
  @Test
  void actualApplicationsImportConfigRegisterDiscoverAndWithdraw() throws Exception {
    runScenario(false);
  }

  void runScenario(boolean withBusiness) throws Exception {
    Properties credentials = new Properties();
    try (var reader = Files.newBufferedReader(Path.of(System.getProperty("t05.nacos-file")))) {
      credentials.load(reader);
    }
    // 测试目标必须独立指定，不能由待检的连接文件自行决定允许写入的实例。
    String server = System.getenv("GEWU_IT_NACOS_SERVER");
    String namespace = System.getenv("GEWU_IT_NACOS_NAMESPACE");
    assertTrue(server != null && !server.isBlank()
        && server.equals(credentials.getProperty("serverAddr")), "Nacos test server not authorized");
    assertTrue(namespace != null && !namespace.isBlank()
        && namespace.equals(credentials.getProperty("namespace")), "Nacos test namespace not authorized");
    assertEquals("DEFAULT_GROUP", credentials.getProperty("group"));
    String group = credentials.getProperty("group");
    String suffix = UUID.randomUUID().toString();
    String commonConfig = "gewu-platform-it-common-" + suffix + ".properties";
    String packageName = "gewu-wp01-t05-package-it-" + suffix;
    String workbenchName = "gewu-wp01-t05-workbench-it-" + suffix;
    Path privateRoot = Files.createTempDirectory("gewu-t05-nacos-");
    Path evidence = SourcePolicy.root().resolve("evidence/t05/nacos-" + suffix);
    Files.createDirectories(evidence);
    B1InstallationScenario business =
        withBusiness ? new B1InstallationScenario(privateRoot, evidence, suffix) : null;
    var configurations = new LinkedHashMap<String, String>();
    int packagePort = availablePort();
    int workbenchPort;
    do {
      workbenchPort = availablePort();
    } while (workbenchPort == packagePort);
    // 两个应用共用配置。服务自己的 Data ID 覆盖共享端口并提供明确注册身份。
    configurations.put(commonConfig, "server.port=0\nspring.cloud.loadbalancer.cache.enabled=false\n");
    configurations.put(
        packageName + ".properties",
        "spring.application.name=" + packageName + "\nserver.port=" + packagePort + "\n");
    configurations.put(
        workbenchName + ".properties",
        "spring.application.name="
            + workbenchName
            + "\nserver.port="
            + workbenchPort
            + "\ngewu.t02.proxy-enabled=true\ngewu.t05.proxy-enabled=true"
            + "\ngewu.t05.package-service-mode=discovery\ngewu.t05.package-service-id="
            + packageName
            + "\n");
    var published = new LinkedHashSet<String>();
    var children = new ArrayList<Process>();
    ConfigService configs = null;
    NamingService naming = null;
    var facts = new LinkedHashMap<String, Object>();
    facts.put(
        "scope",
        withBusiness
            ? "B1-real-installation-and-restarts"
            : "config-import-and-service-discovery-only");
    facts.put("namespace", namespace);
    facts.put("group", group);
    facts.put("packageService", packageName);
    facts.put("workbenchService", workbenchName);
    Throwable primaryFailure = null;
    try {
      configs = NacosFactory.createConfigService(credentials);
      naming = NacosFactory.createNamingService(credentials);
      awaitAvailable(configs, naming);
      assertTrue(naming.getAllInstances(packageName, group, false).isEmpty());
      assertTrue(naming.getAllInstances(workbenchName, group, false).isEmpty());
      for (var item : configurations.entrySet()) {
        assertNull(configs.getConfig(item.getKey(), group, 5000), "test config collision");
        // Retain ownership even if publish acknowledgement is lost; finally queries exact bytes.
        published.add(item.getKey());
        assertTrue(configs.publishConfig(item.getKey(), group, item.getValue(), "properties"));
        awaitConfigPublished(configs, item.getKey(), group, item.getValue());
      }
      Path proxy = privateRoot.resolve("proxy.properties");
      Files.writeString(
          proxy,
          "service-bearer="
              + (business == null
                  ? "isolated-nacos-transport-" + UUID.randomUUID()
                  : business.serviceToken())
              + "\n");
      var packageProcess =
          start("package-service", packageName, commonConfig, credentials, privateRoot, evidence, null, business);
      children.add(packageProcess);
      awaitInstance(naming, packageName, group, packagePort, packageProcess);
      var workbenchProcess =
          start(
              "workbench-service",
              workbenchName,
              commonConfig,
              credentials,
              privateRoot,
              evidence,
              proxy,
              business);
      children.add(workbenchProcess);
      awaitInstance(naming, workbenchName, group, workbenchPort, workbenchProcess);
      facts.put("configImportAndRegistration", "PASSED");
      var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
      URI uri =
          URI.create("http://127.0.0.1:" + workbenchPort + "/api/t05/spaces/test/installations");
      // Business services deliberately disabled in this test: real upstream returns 404, not a fake
      // install ACK.
      int upstreamStatus = withBusiness ? 401 : 404;
      assertEquals(upstreamStatus, post(client, uri));
      facts.put("discoveredUpstreamHttp", upstreamStatus);
      if (business != null) business.install(client, "http://127.0.0.1:" + workbenchPort, facts);
      stop(packageProcess);
      awaitAbsent(naming, packageName, group);
      assertEquals(503, post(client, uri));
      facts.put("stoppedUpstream", 503);
      // Recreate the actual application; no client write replay or fabricated registry instance.
      packageProcess =
          start("package-service", packageName, commonConfig, credentials, privateRoot, evidence, null, business);
      children.add(packageProcess);
      awaitInstance(naming, packageName, group, packagePort, packageProcess);
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      int status;
      do {
        status = post(client, uri);
        if (status == upstreamStatus) break;
        Thread.sleep(200);
      } while (System.nanoTime() < deadline);
      assertEquals(upstreamStatus, status);
      facts.put("restartedUpstream", upstreamStatus);
      if (business != null) {
        business.verifyOriginal(
            client, "http://127.0.0.1:" + workbenchPort, facts, "packageRestart");
        stop(workbenchProcess);
        awaitAbsent(naming, workbenchName, group);
        workbenchProcess =
            start(
                "workbench-service",
                workbenchName,
                commonConfig,
                credentials,
                privateRoot,
                evidence,
                proxy,
                business);
        children.add(workbenchProcess);
        awaitInstance(naming, workbenchName, group, workbenchPort, workbenchProcess);
        business.verifyOriginal(
            client, "http://127.0.0.1:" + workbenchPort, facts, "workbenchRestart");
        business.verifyPersistentFacts(facts);
      }
    } catch (Exception | AssertionError failure) {
      primaryFailure = failure;
      facts.put("failureType", failure.getClass().getSimpleName());
      throw failure;
    } finally {
      for (Process child : children) stop(child);
      try {
        if (naming != null && !children.isEmpty()) {
          awaitAbsent(naming, packageName, group);
          awaitAbsent(naming, workbenchName, group);
          facts.put("instancesWithdrawn", true);
        }
        if (configs != null) {
          for (String id : published) {
            String current = configs.getConfig(id, group, 5000);
            if (current != null) {
              assertEquals(
                  configurations.get(id), current, "owned config changed; preserve for review");
              assertTrue(configs.removeConfig(id, group));
            }
            awaitConfigAbsent(configs, id, group);
          }
          facts.put("ownedConfigsRemoved", true);
        }
      } catch (Exception | AssertionError cleanupFailure) {
        facts.put("cleanupConfirmed", false);
        if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
        else throw cleanupFailure;
      } finally {
        if (configs != null) configs.shutDown();
        if (naming != null) naming.shutDown();
        Files.writeString(
            evidence.resolve("facts.json"),
            tools.jackson.databind.json.JsonMapper.builder()
                .build()
                .writerWithDefaultPrettyPrinter()
                .writeValueAsString(facts));
        // This directory was uniquely created here, never a configured external resource root.
        if (business == null || business.mayRemovePrivateRoot()) {
          try (var paths = Files.walk(privateRoot)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
          }
        } else {
          // Preserve host/runtime/receipt material of an unresolved accepted responsibility.
          Files.writeString(evidence.resolve("retained-private-root.txt"), privateRoot.toString());
        }
      }
    }
  }

  private static Process start(
      String module,
      String name,
      String commonConfig,
      Properties source,
      Path root,
      Path evidence,
      Path proxy,
      B1InstallationScenario business)
      throws Exception {
    Properties properties = new Properties();
    properties.setProperty("spring.profiles.active", "t02-isolated-test");
    properties.setProperty("server.address", "127.0.0.1");
    properties.setProperty(
        "spring.config.import",
        "nacos:" + commonConfig + "?group=DEFAULT_GROUP&refreshEnabled=false,"
            + "nacos:" + name + ".properties?group=DEFAULT_GROUP&refreshEnabled=false");
    for (String feature : List.of("config", "discovery")) {
      String prefix = "spring.cloud.nacos." + feature + ".";
      properties.setProperty(prefix + "enabled", "true");
      properties.setProperty(prefix + "server-addr", source.getProperty("serverAddr"));
      properties.setProperty(prefix + "namespace", source.getProperty("namespace"));
      properties.setProperty(prefix + "group", source.getProperty("group"));
      properties.setProperty(prefix + "username", source.getProperty("username"));
      properties.setProperty(prefix + "password", source.getProperty("password"));
    }
    properties.setProperty("spring.cloud.nacos.discovery.ip", "127.0.0.1");
    properties.setProperty("spring.cloud.nacos.discovery.metadata.test-owner", name);
    if (proxy != null) properties.setProperty("gewu.t02.proxy-file", proxy.toString());
    if (business != null && module.equals("package-service")) business.configure(properties);
    Path file = root.resolve(module + ".properties");
    try (var writer = Files.newBufferedWriter(file)) {
      properties.store(writer, "isolated integration only");
    }
    Path home = root.resolve(module + "-home");
    Files.createDirectories(home);
    Path temporary = root.resolve(module + "-tmp");
    Files.createDirectories(temporary);
    Path log = evidence.resolve(module + "-" + UUID.randomUUID() + ".log");
    var builder =
        new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
            "-Dfile.encoding=UTF-8",
            "-Duser.home=" + home,
            "-Djava.io.tmpdir=" + temporary,
            "-jar",
            SourcePolicy.root()
                .resolve(module + "/target/" + module + "-0.1.0-SNAPSHOT.jar")
                .toString(),
            "--spring.config.additional-location=" + file.toUri());
    String systemRoot = builder.environment().get("SystemRoot"),
        windir = builder.environment().get("WINDIR");
    builder.environment().clear();
    if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
    if (windir != null) builder.environment().put("WINDIR", windir);
    return builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
  }

  private static int post(HttpClient client, URI uri) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer isolated-nacos-test")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(),
            HttpResponse.BodyHandlers.discarding())
        .statusCode();
  }

  private static int availablePort() throws IOException {
    try (var socket = new java.net.ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static void awaitAvailable(ConfigService configs, NamingService naming) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    do {
      if ("UP".equals(configs.getServerStatus()) && "UP".equals(naming.getServerStatus())) return;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    fail("Nacos config and naming clients did not become ready");
  }

  private static void awaitInstance(
      NamingService naming, String name, String group, int port, Process child) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
    while (System.nanoTime() < deadline) {
      assertTrue(child.isAlive(), "application exited; inspect owned application log");
      if (naming.selectInstances(name, group, true, false).stream()
          .anyMatch(i -> i.getIp().equals("127.0.0.1") && i.getPort() == port)) return;
      Thread.sleep(200);
    }
    fail("application did not register imported identity and port");
  }

  private static void awaitAbsent(NamingService naming, String name, String group)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    do {
      if (naming.getAllInstances(name, group, false).isEmpty()) return;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    fail("owned instances not withdrawn");
  }

  private static void awaitConfigPublished(ConfigService configs, String id, String group, String expected)
      throws Exception {
    // 发布已被接纳后，等待读路径上的准确字节可见，再启动实际服务读取该配置。
    // 配置出现但内容不一致属于失败，不能通过继续发布覆盖。
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    do {
      String current = configs.getConfig(id, group, 5000);
      if (current != null) {
        assertEquals(expected, current, "published test config differs");
        return;
      }
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    fail("published test config not yet observable");
  }

  private static void awaitConfigAbsent(ConfigService configs, String id, String group)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    do {
      if (configs.getConfig(id, group, 5000) == null) return;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    fail("owned config removal not yet observable");
  }

  private static void stop(Process child) throws Exception {
    if (!child.isAlive()) return;
    child.destroy();
    if (!child.waitFor(15, TimeUnit.SECONDS)) {
      child.destroyForcibly();
      assertTrue(child.waitFor(10, TimeUnit.SECONDS), "owned application remains alive");
    }
  }
}
