package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.WorkbenchMessages.GraphRef;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplay.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 同一份脚本在第二台设备只保留首报，缺口来自原采样有效期，不能用主机时间补足。 */
final class PowerTrialSamples {
  static Step data(String member, long time) {
    var raw = write(Map.of("deviceId", "d" + member, "timestamp", time,
        "properties", Map.of("temp", 79, "power", 60, "inlet", 0.5, "outlet", 1.2)));
    return new Step(Kind.DATA, time, member, time, null, raw);
  }

  static Step mark(String member, long time) {
    return new Step(Kind.PROGRESS, time, member, null, time, null);
  }

  static Script sample() {
    return new Script("two-pumps", "minute", "expiry", List.of(
        data("P101", 0), data("P102", 0), data("P101", 15000),
        mark("P101", 20000), new Step(Kind.RESTART, 20000, null, null, null, null),
        data("P101", 30000), data("P101", 45000), mark("P101", 60000), mark("P102", 60000)),
        60000, List.of(new Value(60000, "P101|0|60000|GOOD|60000|0|1|1|NONE"),
            new Value(60000, "P102|0|60000|UNKNOWN|15000|45000|0.25|UNAVAILABLE|EXPIRED")));
  }

  /** 仅测试目录持有原图和快照。页面只能选择脚本，不能给自己签发试算依据。 */
  static void install(Path root, GraphRef graph, PreparedGraphSnapshot draft, String snapshot) {
    var terminal = read(draft.graphJson()).at("/terminals/0");
    var target = terminal.has("bindingRevision") ? string(terminal, "bindingRevision") : "0";
    var material = write(Map.of("graphDigest", PackageDigest.ofBytes(draft.graphJson().getBytes(UTF_8)).value(),
        "snapshotDigest", snapshot, "validMillis", 15000, "targetRevision", target,
        "partitionBytes", 65536, "partitionTimers", 128, "memberBytes", 2048, "memberTimers", 64,
        "scripts", List.of(sample())));
    try {
      Files.writeString(root.resolve(TrialCatalog.file(TrialReplayIT.ACTOR, graph)), material);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }
}
