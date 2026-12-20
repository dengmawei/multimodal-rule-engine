package io.gewu.platform.control.persistence;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PartitionCoordinator;
import io.gewu.platform.control.application.PartitionDelivery.*;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery.State;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/** 在提交中断、接管与重读联验的同一日志上驱动生产适配器。实效和请求次数由独立进程的文件核对。 */
final class HttpDeliveryCheck {
  interface Restart { void query() throws Exception; }

  private static Properties settings(Path config) throws Exception {
    var props = new Properties();
    try (var reader = Files.newBufferedReader(config)) { props.load(reader); }
    return props;
  }

  private static final Target TARGET = new Target(new Identity("A"), new Revision("7"));

  private static Sink connect(Properties props) {
    return new HttpResultSink(TARGET, "http://127.0.0.1:" + props.getProperty("port"),
        props.getProperty("token"), Duration.ofSeconds(3));
  }

  /** 独立 JVM 只从已提交日志恢复进度，不能携带原进程的尝试或回执缓存。 */
  static void queryWhileBlocked(PartitionCoordinator control, Path config) throws Exception {
    var effect = control.committed(3).frame().outbox().get(0).effectId();
    var pending = control.delivery(effect);
    assertEquals(State.UNKNOWN, pending.progress().state());
    assertEquals(1, pending.progress().attemptNo());
    assertEquals(pending, control.deliverNext(control.owner(), connect(settings(config))).orElseThrow());
  }

  static Map<String, Object> run(Supplier<PartitionCoordinator> open, Path config, Restart restart) throws Exception {
    var props = settings(config);
    var store = Path.of(props.getProperty("store"));
    var report = new LinkedHashMap<String, Object>();
    Status lost;
    List<String> effects;
    List<String> puts;
    try (var control = open.get()) {
      var sink = connect(props);
      effects = List.of(2L, 3L, 4L).stream()
          .map(seq -> control.committed(seq).frame().outbox().get(0).effectId().value()).toList();
      var first = control.deliverNext(control.owner(), sink).orElseThrow();
      assertEquals(State.ACKNOWLEDGED, first.progress().state());
      lost = control.deliverNext(control.owner(), sink).orElseThrow();
      assertEquals(State.UNKNOWN, lost.progress().state());
      assertEquals(Hold.NONE, lost.hold());
      var attempt = lost.progress().attempt();
      var result = lost.progress().delivery().result();
      assertEquals(TARGET, attempt.target());
      assertEquals(1, attempt.attemptNo());
      assertEquals(effects.get(1), attempt.effectId().value());
      assertEquals(702, result.trigger().offset());
      assertEquals(effects.get(1), Files.readString(store.resolve("lost-receipt")));

      var blocked = control.deliverNext(control.owner(), sink).orElseThrow();
      assertEquals(lost, blocked);
      assertEquals(List.of(effects.get(1)), Files.readAllLines(store.resolve("blocked.log")));
      assertEquals(State.PENDING, control.delivery(new Identity(effects.get(2))).progress().state());
      puts = Files.readAllLines(store.resolve("put-requests.log"));
      assertEquals(2, puts.size());
      assertEquals(effects.get(1) + " " + attempt.attemptId().value(), puts.get(1));
      assertEquals(effects.subList(0, 2), Files.readAllLines(store.resolve("applied.log")));
      report.put("triggerId", result.trigger().triggerId());
      report.put("outputId", result.outputId());
      report.put("effectId", attempt.effectId());
      report.put("attemptId", attempt.attemptId());
      report.put("lost", lost);
      report.put("blocked", blocked.progress().state());
    }

    var effect = lost.progress().attempt().effectId();
    Status confirmed;
    restart.query();
    try (var control = open.get()) {
      assertEquals(lost, control.delivery(effect));
      var sink = connect(props);
      report.put("restartedQuery", control.delivery(effect).progress().state());
      var blocked = Files.readAllLines(store.resolve("blocked.log"));
      assertEquals(Collections.nCopies(2, effect.value()), blocked);
      report.put("blockedQueries", blocked);
      Files.createFile(store.resolve("lookup-resumed"));

      confirmed = control.deliverNext(control.owner(), sink).orElseThrow();
      assertEquals(State.ACKNOWLEDGED, confirmed.progress().state());
      assertEquals(lost.progress().delivery(), confirmed.progress().delivery());
      assertEquals(1, confirmed.progress().attemptNo());
      assertEquals(puts, Files.readAllLines(store.resolve("put-requests.log")));
      report.put("receiptId", confirmed.progress().receiptId());
      report.put("recovered", confirmed.progress().state());
      assertEquals(State.ACKNOWLEDGED, control.deliverNext(control.owner(), sink).orElseThrow().progress().state());
    }

    try (var control = open.get()) {
      assertEquals(confirmed, control.delivery(effect));
      assertTrue(control.deliverNext(control.owner(), connect(props)).isEmpty());
      assertEquals(4, control.head().commitSeq());
      var actual = new ArrayList<String>();
      for (int i = 0; i < effects.size(); i++) {
        var body = Files.readAllBytes(store.resolve(effects.get(i) + ".effect"));
        var output = control.committed(i + 2).update().outputs().get(0);
        assertArrayEquals(PartitionUpdate.decode(output.payload()), body);
        actual.add(new String(body, UTF_8));
      }
      assertEquals("{\"groupId\":\"G1\",\"meanC\":30.0}", actual.get(1));
      report.put("appliedBodies", actual);
    }

    var applied = Files.readAllLines(store.resolve("applied.log"));
    var queries = Files.readAllLines(store.resolve("lookup-requests.log"));
    var requests = Files.readAllLines(store.resolve("put-requests.log"));
    assertEquals(effects, applied);
    assertEquals(effects, requests.stream().map(line -> line.split(" ")[0]).toList());
    assertEquals(Collections.nCopies(3, effect.value()), queries);
    report.put("applied", applied);
    report.put("puts", requests);
    report.put("queries", queries);
    return report;
  }
}
