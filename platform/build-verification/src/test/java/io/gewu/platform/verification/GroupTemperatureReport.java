package io.gewu.platform.verification;

import static io.gewu.platform.verification.GroupTemperatureReplay.*;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.*;
import java.util.*;

/** 按实际落地顺序逐条比较。请求日志不能代替落地证据，文件存在也不能代替在线查证。 */
record GroupTemperatureReport(String mode, String branch, List<Target> targets, String firstDifference) {
  record Row(int ordinal, Effect expected, String actualId, String actualPayload,
             String confirmation, String difference) {}
  record Target(String target, int attempts, int applied, int pending, String lostReceipt,
                List<String> blocked, List<Row> rows, String firstDifference) {}

  static GroupTemperatureReport check(HttpClient http, Path run, GroupTemperatureReplay replay,
      Map<Integer, KafkaRunFixture.RawPosition> positions, String mode) throws Exception {
    var expected = replay.expected(positions);
    var targets = new ArrayList<Target>();
    String first = null;
    for (var name : TARGETS) {
      var probe = new ReceiptProbe(http, run.resolve(name), name);
      var effects = expected.stream().filter(e -> name.equals(e.target())).toList();
      var fault = name.equals("A") ? replay.branch.loseAckOnDelivery() : null;
      var result = inspect(name, probe, effects, fault);
      targets.add(result);
      if (first == null && result.firstDifference() != null) first = name + " " + result.firstDifference();
    }
    var report = new GroupTemperatureReport(mode, replay.branch.name(), targets, first);
    Files.writeString(run.resolve("report.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
    return report;
  }

  private static Target inspect(String name, ReceiptProbe probe, List<Effect> expected, Integer fault)
      throws IOException, InterruptedException {
    var store = probe.store;
    var attempts = lines(store, "put-requests.log");
    var order = lines(store, "applied.log");
    var blocked = lines(store, "blocked.log");
    String lost = Files.exists(store.resolve("lost-receipt")) ? Files.readString(store.resolve("lost-receipt")) : null;
    var files = new TreeSet<String>();
    try (var paths = Files.newDirectoryStream(store, "*.effect")) {
      for (var file : paths) files.add(file.getFileName().toString().replaceFirst("\\.effect$", ""));
    }
    // 若在原子落地和追加日志之间中断，仍需报告实际文件，不能推断其顺序或判通过。
    var actual = new ArrayList<>(order);
    var unlogged = new TreeSet<>(files);
    unlogged.removeAll(order);
    actual.addAll(unlogged);
    var rows = new ArrayList<Row>();
    var pending = new HashSet<String>();
    var differences = new ArrayList<String>();
    for (int i = 0; i < Math.max(expected.size(), actual.size()); i++) {
      var want = i < expected.size() ? expected.get(i) : null;
      String id = i < actual.size() ? actual.get(i) : null;
      String payload = id != null && files.contains(id) ? Files.readString(store.resolve(id + ".effect")) : null;
      String confirmation = id == null ? "MISSING" : probe.lookup(id, payload);
      if ("BLOCKED".equals(confirmation) && !id.equals(lost) && payload != null
          && probe.previouslyConfirmed(id, payload)) {
        confirmation = "CONFIRMED";
      }
      if (id != null && !"CONFIRMED".equals(confirmation)) pending.add(id);
      String diff = null;
      if (want == null) diff = "EXTRA";
      else if (payload == null) diff = "MISSING";
      else if (!want.id().equals(id)) diff = "IDENTITY_OR_ORDER";
      else if (!want.payload().equals(payload)) diff = "CONTENT";
      else if (!"CONFIRMED".equals(confirmation)) diff = confirmation;
      if (diff != null) differences.add("#" + (i + 1) + " " + diff);
      rows.add(new Row(i + 1, want, id, payload, confirmation, diff));
    }

    if (actual.isEmpty()) {
      // 即使 B 没有预期效果也必须验证其端点、目标身份和授权可用。
      String status = probe.lookup("effect-" + "0".repeat(64), null);
      if (!"ABSENT".equals(status)) differences.add(status);
    }
    if (!unlogged.isEmpty() || order.size() != files.size()) differences.add("INCOMPLETE_JOURNAL");
    if (!attempts.equals(lines(store, "put-requests.log"))) differences.add("CONCURRENT_DELIVERY");
    var submitted = new HashSet<String>();
    for (var attempt : attempts) submitted.add(attempt.split(" ")[0]);
    if (!submitted.equals(files)) {
      submitted.removeAll(files);
      pending.addAll(submitted);
      differences.add("ATTEMPT_MISMATCH");
    }
    if (!lines(store, "conflicts.log").isEmpty()) differences.add("CONFLICT");
    if (fault == null) {
      if (lost != null || !blocked.isEmpty()) differences.add("UNEXPECTED_FAULT");
    } else {
      var wanted = expected.get(fault - 1).id();
      if (!wanted.equals(lost)) differences.add("FAULT_NOT_HIT");
      else if (!blocked.contains(wanted)) differences.add("LOOKUP_NOT_BLOCKED");
    }
    return new Target(name, attempts.size(), files.size(), pending.size(), lost, blocked, rows,
        differences.isEmpty() ? null : differences.get(0));
  }

  private static List<String> lines(Path store, String file) throws IOException {
    var path = store.resolve(file);
    return Files.exists(path) ? Files.readAllLines(path) : List.of();
  }
}
