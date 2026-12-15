package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InputProgress.*;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Command;
import io.gewu.platform.control.domain.RunStart.Spec;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.StageExchange;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** 生产 MyBatis 接管路径和真实非生产事务库。第二个 JVM 只用原接管身份读回历史回执。 */
class TimeInputExternalIT {
  private static final Revision DEPENDENCIES = new Revision("1");

  @Test @Timeout(120)
  void authenticScopeSerializesInputAndSurvivesLossOfTheOriginalProcess(@TempDir Path temp) throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var dataSource = ControlPersistence.dataSource(configuration(config))) {
      applyInputMigration(dataSource);
      var store = store(dataSource);
      var planBytes = Files.readAllBytes(Path.of(System.getProperty("time.input.plan")));
      var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(planBytes),
          new String(planBytes, StandardCharsets.UTF_8));
      var plan = ExecutionPlanCodec.read(frozen);
      var actor = actor("time-input-it-" + UUID.randomUUID());
      var start = new Command("time-start", "time-task", "time-graph", "1", plan.planFingerprint().value());
      var run = store.fix(actor, store.accept(actor, start), Spec.from(start, frozen));
      var registration = new RegistrationRequest(DEPENDENCIES,
          List.of(new Partition("p0", 1), new Partition("p1", 1)));
      var ready = store.registerTimeInput(actor, run, registration);
      var a = ready.lanes().get(0).dependency();
      var b = ready.lanes().get(1).dependency();
      var firstData = data(a, 1, "sample-e1");
      var watermark = InputProgressTest.input(a, 2, Kind.WATERMARK, 60);
      var emptyPartitionWatermark = InputProgressTest.input(b, 1, Kind.WATERMARK, 65);
      assertEquals("TIME_INPUT_LANE_GAP", assertThrows(RunStartException.class,
          () -> store.admitTimeInput(actor, run, watermark)).code());
      assertEquals("TIME_INPUT_DEPENDENCIES_STALE", assertThrows(RunStartException.class,
          () -> store.admitTimeInput(actor, run, new Request(new Revision("2"), firstData.input()))).code());
      assertEquals("DURABLE_ACCEPTED", store.admitTimeInput(actor, run, firstData).state());
      // 已完成接管的 POST 响应可丢失。新 JVM 查询的是同一个原始身份，而非再次发 W。
      store.admitTimeInput(actor, run, watermark);
      var reopened = lookupInNewProcess(config, actor.spaceId(), run.requestId(),
          watermark.input().deliveryId().value(), temp);
      var original = store.readTimeInputReceipt(actor, run, watermark.input().deliveryId().value());
      assertEquals(original.digest(), reopened.strip());
      assertEquals(original, store.admitTimeInput(actor, run, watermark));
      assertEquals("TIME_INPUT_DELIVERY_CONFLICT", assertThrows(RunStartException.class,
          () -> store.admitTimeInput(actor, run, InputProgressTest.input(a, 2, Kind.WATERMARK, 61))).code());
      assertEquals("TIME_INPUT_EVENT_ID_ALREADY_BOUND", assertThrows(RunStartException.class,
          () -> store.admitTimeInput(actor, run, data(a, 3, "sample-e1"))).code());
      var unauthorized = new Actor(actor.tenantId(), actor.orgId(), actor.spaceId(),
          "another-account", actor.serviceActor(), Long.MAX_VALUE);
      assertTrue(Set.of(403, 404).contains(assertThrows(RunStartException.class,
          () -> store.admitTimeInput(unauthorized, run, emptyPartitionWatermark)).status()));
      assertEquals("DURABLE_ACCEPTED", store.admitTimeInput(actor, run, emptyPartitionWatermark).state());
      var progress = store.readTimeInput(actor, run);
      assertEquals(List.of(2L, 1L), progress.lanes().stream().map(Cursor::admitted).toList());
      assertTrue(progress.lanes().stream().allMatch(lane -> lane.settled() == 0));
      assertNull(progress.binding().safeWatermarkMillis());
      var aborting = store.beginAbort(actor, run, "TEST_CANCEL");
      assertEquals("TIME_INPUT_SETTLEMENT_REQUIRED", assertThrows(RunStartException.class,
          () -> store.requireSampleSettled(actor, aborting)).code());
      assertEquals("TIME_INPUT_GATE_CLOSED", assertThrows(RunStartException.class,
          () -> store.admitTimeInput(actor, aborting, InputProgressTest.input(a, 3, Kind.INPUT_END, 0))).code());
      assertEquals(original, store.readTimeInputReceipt(actor, aborting, watermark.input().deliveryId().value()));
      System.out.printf("TIME_INPUT_RECEIPT_RESTORED operation=%s lane=%s digest=%s%n",
          run.operationId(), original.laneId(), original.digest());
    }
  }

  @Test @Timeout(120)
  void kafkaOffsetAndInputAreCommittedTogetherAndReadBackAfterRestart() throws Exception {
    Path config = Path.of(System.getProperty("t02.connections"));
    try (var database = ControlPersistence.dataSource(configuration(config))) {
      applyInputMigration(database);
      applyMigration(database, "V040__task_kafka_source_checkpoint.sql");
      var store = store(database, true);
      var planBytes = Files.readAllBytes(Path.of(System.getProperty("time.input.plan")));
      var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(planBytes),
          new String(planBytes, StandardCharsets.UTF_8));
      var plan = ExecutionPlanCodec.read(frozen);
      var actor = actor("kafka-source-it-" + UUID.randomUUID());
      var start = new Command("kafka-start", "time-task", "time-graph", "1", plan.planFingerprint().value());
      var run = store.fix(actor, store.accept(actor, start), Spec.from(start, frozen));
      var partition = new KafkaIngress.Partition("isolated-kafka", "fixture-topic-a", "device-data", 0);
      var registration = new KafkaIngress.Registration(DEPENDENCIES,
          List.of(new KafkaIngress.Start(partition, 10)), null, null);

      var binding = store.registerKafkaIngress(actor, run, registration);
      var cursor = binding.get(0);
      var lane = new Dependency(partition.sourceId(), cursor.laneId(), 1);
      var first = data(lane, 1, "kafka-sample-1").input().eventPayload();
      var second = data(lane, 2, "kafka-sample-2").input().eventPayload();
      assertEquals("KAFKA_SOURCE_ADAPTER_REQUIRED", assertThrows(RunStartException.class,
          () -> store.admitTimeInput(actor, run, data(lane, 1, "http-bypass"))).code());

      var accepted = store.acceptKafkaIngress(actor, run, partition, 10, 10, 2, KafkaIngress.Body.data(first));
      assertEquals("DURABLE_ACCEPTED", accepted.receipt().state());
      var restarted = store(database, true);
      assertEquals(List.of(accepted.checkpoint()), restarted.readKafkaIngress(actor, run));
      var repeated = restarted.acceptKafkaIngress(actor, run, partition, 10, 10, 2, KafkaIngress.Body.data(first));
      assertEquals(accepted.checkpoint(), repeated.checkpoint());
      assertNull(repeated.receipt());

      // 二次提交复用采样身份，入箱拒绝时，Kafka 原生位置和逻辑游标都应保留在原事务前沿。
      assertEquals("TIME_INPUT_EVENT_ID_ALREADY_BOUND", assertThrows(RunStartException.class,
          () -> restarted.acceptKafkaIngress(actor, run, partition, 11, 17, 2, KafkaIngress.Body.data(first))).code());
      assertEquals(accepted.checkpoint(), restarted.readKafkaIngress(actor, run).get(0));
      var differentSpace = actor("unrelated-kafka-fixture");
      assertTrue(Set.of(403, 404).contains(assertThrows(RunStartException.class,
          () -> restarted.readKafkaIngress(differentSpace, run)).status()));
      var changedStart = new KafkaIngress.Registration(DEPENDENCIES,
          List.of(new KafkaIngress.Start(partition, 11)), null, null);
      assertEquals("KAFKA_SOURCE_BINDING_CHANGED", assertThrows(RunStartException.class,
          () -> restarted.registerKafkaIngress(actor, run, changedStart)).code());

      // 检查点条件更新失败时，前一步实际插入的入箱材料也必须随事务回滚。
      var failing = store(database, true, delegate -> (KafkaIngressMapper) java.lang.reflect.Proxy.newProxyInstance(
          KafkaIngressMapper.class.getClassLoader(), new Class<?>[]{KafkaIngressMapper.class}, (proxy, method, args) -> {
            if ("advance".equals(method.getName())) return 0;
            try {
              return method.invoke(delegate, args);
            } catch (java.lang.reflect.InvocationTargetException failure) {
              throw failure.getCause();
            }
          }));
      assertEquals("KAFKA_SOURCE_CHECKPOINT_UPDATE_LOST", assertThrows(RunStartException.class,
          () -> failing.acceptKafkaIngress(actor, run, partition, 11, 17, 2, KafkaIngress.Body.data(second))).code());
      assertEquals(accepted.checkpoint(), restarted.readKafkaIngress(actor, run).get(0));
      assertEquals(1, restarted.readTimeInput(actor, run).lanes().get(0).admitted());
      var afterGap = restarted.acceptKafkaIngress(actor, run, partition, 11, 17, 2, KafkaIngress.Body.data(second));
      assertEquals(18, afterGap.checkpoint().nextOffset());
      assertEquals(2, afterGap.receipt().laneSequence());
      assertEquals(afterGap.receipt(), restarted.readTimeInputReceipt(actor, run, partition.deliveryId(17).value()));
    }
  }

  static MyBatisRunStartStore store(DataSource source) throws Exception {
    return store(source, false);
  }

  static MyBatisRunStartStore store(DataSource source, boolean kafka) throws Exception {
    return store(source, kafka, java.util.function.UnaryOperator.identity());
  }

  private static MyBatisRunStartStore store(DataSource source, boolean kafka,
      java.util.function.UnaryOperator<KafkaIngressMapper> checkpointMapper) throws Exception {
    var sessions = new SqlSessionTemplate(ControlPersistence.sessions(source));
    return new MyBatisRunStartStore(sessions.getMapper(RunStartMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), Clock.systemUTC(), null,
        SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS, SampleExecution.MAX_CAPTURE_EFFECTS,
        sessions.getMapper(TimeInputMapper.class), null, null, null, StageExchange.MAX_RETAINED_RECORDS,
        null, null, null, null, null, null, false,
        kafka ? checkpointMapper.apply(sessions.getMapper(KafkaIngressMapper.class)) : null);
  }

  static Properties configuration(Path path) throws Exception {
    var settings = new Properties();
    try (var reader = Files.newBufferedReader(path)) { settings.load(reader); }
    String allowed = Boolean.getBoolean("wp17.local-database") ? "127\\.0\\.0\\.1:[1-9][0-9]{0,4}" : approvedMysqlHostPattern() + ":3306";
    assertTrue(settings.getProperty("jdbc.url").matches("jdbc:mysql://" + allowed + "/gewu_it\\?.*"));
    return settings;
  }

  static Actor actor(String space) {
    return new Actor("tenant-test", "org-test", space, "operator", "control-service", Long.MAX_VALUE);
  }

  static void applyInputMigration(DataSource source) throws Exception {
    applyMigration(source, "V017__task_time_input.sql");
  }

  static void applyMigration(DataSource source, String filename) throws Exception {
    try (var connection = source.getConnection(); var script = new InputStreamReader(
        TimeInputExternalIT.class.getResourceAsStream("/db/migration/" + filename), StandardCharsets.UTF_8)) {
      assertEquals("gewu_it", connection.getCatalog());
      var runner = new ScriptRunner(connection);
      runner.setLogWriter(null);
      runner.setErrorLogWriter(null);
      runner.setStopOnError(true);
      runner.runScript(script);
    }
  }

  static Request data(Dependency partition, long position, String eventId) {
    var event = new EventRecord(new Identity(eventId), new OutputRecord("measurement", new TextValue("D1"),
        new TimestampValue(10, 0), new ObjectValue(Map.of("groupId", new TextValue("G1"))),
        new Quality(Set.of("GOOD"), null, List.of()), new RecordChange.Append()), Map.of());
    var inputPosition = new LanePosition(new Identity(partition.sourcePartition()), partition.sourceEpoch(), position,
        new Identity(partition.laneId()), position);
    return new Request(DEPENDENCIES, new Input(Kind.DATA, inputPosition, new Identity("data-" + position),
        null, new AppendEventJsonCodec().encode(event)));
  }

  private static String lookupInNewProcess(Path configuration, String space, String request, String delivery, Path temp)
      throws Exception {
    var stdout = temp.resolve("receipt.txt");
    var stderr = temp.resolve("child-errors.txt");
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var process = new ProcessBuilder(java, "-Dfile.encoding=UTF-8",
        "-Dwp17.local-database=" + Boolean.getBoolean("wp17.local-database"), "-cp", System.getProperty("java.class.path"),
        TimeInputReceiptProcess.class.getName(), configuration.toString(), space, request, delivery)
        .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
    try {
      assertTrue(process.waitFor(40, TimeUnit.SECONDS), "receipt process timed out");
      assertEquals(0, process.exitValue(), () -> read(stderr));
      return read(stdout).lines().filter(line -> line.startsWith("digest=")).findFirst().orElseThrow()
          .substring("digest=".length());
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }

  private static String read(Path path) {
    try { return Files.readString(path); }
    catch (java.io.IOException missing) { throw new java.io.UncheckedIOException(missing); }
  }

  // 允许的数据库主机由测试环境独立指定。缺失或格式不合法时，在打开连接前拒绝。
  private static String approvedMysqlHostPattern() {
    String host = System.getenv("GEWU_IT_MYSQL_HOST");
    if (host == null || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) {
      throw new IllegalStateException("GEWU_IT_MYSQL_HOST required for external tests");
    }
    return java.util.regex.Pattern.quote(host);
  }
}
