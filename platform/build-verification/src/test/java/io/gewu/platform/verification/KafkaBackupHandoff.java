package io.gewu.platform.verification;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** 只允许本用例拥有的配置和进程在两个本机 MySQL 实例之间切换。 */
final class KafkaBackupHandoff {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private final Path settings;
  private final Path original;
  private final Path restored;
  private final Path evidence;
  private final List<Service> services;

  record Service(String name, String origin, Properties properties, Process process) {}
  record FrozenDelivery(String targetId, int pending, int unknown, int observed, int acknowledged,
      String firstPendingEffectId) {}
  private enum State { PENDING, UNKNOWN, TARGET_OBSERVED, ACKNOWLEDGED }

  KafkaBackupHandoff(Path privateRuntime, Path evidence, List<Service> services) throws Exception {
    settings = Path.of(required("wp17.switchable-connections")).toRealPath();
    assertEquals(Path.of(required("t02.connections")).toRealPath(), settings);
    String approvedRoot = required("wp17.private-handoff-root");
    var handoffRoot = Path.of(approvedRoot).toRealPath();
    assertTrue(handoffRoot.getFileName().toString().startsWith("wp17-handoff-"));
    assertEquals(handoffRoot, settings.getParent());
    assertFalse(handoffRoot.startsWith(SourcePolicy.root().toRealPath().getParent()));
    restored = Path.of(required("wp17.restore-connections")).toRealPath();
    assertNotEquals(restored, settings);
    original = Files.copy(settings, privateRuntime.resolve("source-database-private.properties"));
    this.evidence = evidence;
    this.services = List.copyOf(services);
  }

  FrozenDelivery restore(Process control, String operationId, FrozenAction afterFreeze) throws Exception {
    stop(control);
    for (int index = services.size() - 1; index >= 0; index--) {
      stop(services.get(index).process());
    }
    // 调度器可能在最后一次 HTTP 查询后完成发送预占。恢复须对照已冻结的原库，而不是较早的观测。
    var frozenDelivery = frozenDelivery(operationId);
    afterFreeze.run();
    Path result = evidence.resolve("pending-restore-snapshot.json");
    var command = new ProcessBuilder(required("wp17.restore-pwsh"), "-NoProfile", "-File",
        SourcePolicy.root().resolve("build-support/wp17-restore-local-mysql.ps1").toString(),
        "-MySqlBin", required("wp17.restore-mysql-bin"),
        "-SourceFacts", required("wp17.restore-source-facts"),
        "-TargetFacts", required("wp17.restore-target-facts"),
        "-PrivateBackupDirectory", settings.getParent().toString(),
        "-EvidenceFile", result.toString());
    var process = command.redirectErrorStream(true).redirectOutput(evidence.resolve("pending-restore-snapshot.log").toFile()).start();
    assertTrue(process.waitFor(55, TimeUnit.SECONDS), "MySQL 恢复命令未结束");
    assertEquals(0, process.exitValue(), "恢复脚本须通过两个独立实例的核对");
    var snapshot = JSON.readTree(Files.readString(result));
    assertTrue(snapshot.required("controlIdentityAndKafkaCheckpointsMatch").asBoolean());
    assertTrue(snapshot.required("frameAndDeliveryEvidenceMatch").asBoolean());
    Files.copy(restored, settings, StandardCopyOption.REPLACE_EXISTING);
    return frozenDelivery;
  }

  @FunctionalInterface
  interface FrozenAction { void run() throws Exception; }

  List<Map<String, Object>> restorePackageMaterials(String space, String runId) throws Exception {
    var archive = Files.createDirectory(settings.getParent().resolve("package-archive"));
    return RunBackupObjectsIT.restoreRunPackages(RunBackupObjectsIT.archiveRunPackages(space, runId, archive), restored);
  }

  private static FrozenDelivery frozenDelivery(String operationId) throws Exception {
    try (var db = PreviewApplicationsIT.evidenceConnection()) {
      db.setReadOnly(true);
      String targetId;
      try (var binding = db.prepareStatement("SELECT target_id FROM task_time_delivery_binding WHERE operation_id=?")) {
        binding.setString(1, operationId);
        try (var rows = binding.executeQuery()) {
          assertTrue(rows.next(), "冻结原运行必须保留目标绑定");
          targetId = rows.getString(1);
          assertFalse(rows.next());
        }
      }

      var counts = new EnumMap<State, Integer>(State.class);
      String firstPending = null;
      try (var effects = db.prepareStatement(
          "SELECT effect_id,state FROM task_time_delivery_effect WHERE operation_id=? ORDER BY enqueue_seq")) {
        effects.setString(1, operationId);
        try (var rows = effects.executeQuery()) {
          while (rows.next()) {
            var state = State.valueOf(rows.getString(2));
            counts.merge(state, 1, Integer::sum);
            if (firstPending == null && state != State.ACKNOWLEDGED) {
              firstPending = rows.getString(1);
            }
          }
        }
      }
      return new FrozenDelivery(targetId, counts.getOrDefault(State.PENDING, 0), counts.getOrDefault(State.UNKNOWN, 0),
          counts.getOrDefault(State.TARGET_OBSERVED, 0), counts.getOrDefault(State.ACKNOWLEDGED, 0), firstPending);
    }
  }

  void restartApplications(Launcher launcher) throws Exception {
    for (var service : services) {
      if ("worker-service".equals(service.name())) replaceWorkerDirectory(service.properties());
      String actual = launcher.start(service.name(), service.properties());
      assertEquals(service.origin(), actual);
    }
  }

  private static void replaceWorkerDirectory(Properties properties) throws Exception {
    Path runtime = Path.of(properties.getProperty("gewu.worker-preparation.runtime-file"));
    var worker = new Properties();
    try (var reader = Files.newBufferedReader(runtime)) {
      worker.load(reader);
    }
    Path newDirectory = Files.createTempDirectory(runtime.getParent(), "restored-worker-material-");
    worker.setProperty("workspace.directory", newDirectory.toString());
    PreviewApplicationsIT.save(runtime, worker);
  }

  void restoreTestConfiguration() throws Exception {
    Files.copy(original, settings, StandardCopyOption.REPLACE_EXISTING);
  }

  private static void stop(Process owned) throws Exception {
    if (!owned.isAlive()) return;
    owned.destroyForcibly();
    assertTrue(owned.waitFor(10, TimeUnit.SECONDS), "原测试进程未停止");
  }

  private static String required(String key) {
    return java.util.Objects.requireNonNull(System.getProperty(key), key);
  }

  @FunctionalInterface
  interface Launcher {
    String start(String module, Properties properties) throws Exception;
  }
}
