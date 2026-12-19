package io.gewu.platform.verification;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.PartitionCommit;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.verification.GroupTemperatureReference.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;

/** 复用 G1 独立复算结果生成 Worker 侧样例。样本别名映射到模拟来源偏移，不充当阶段游标。 */
final class RecoverySamples {
  private RecoverySamples() {}

  static final Identity SPACE = new Identity("plant");
  static final Identity RUN = new Identity("run-g1");
  static final Partition GROUP = partition("V3", "mean", "p0");
  static final Target A = new Target(new Identity("A"), new Revision("7"));
  static final Target B = new Target(new Identity("B"), new Revision("1"));
  static final Boundary START = start(GROUP, 20);
  static final Permit OWNER = owner(GROUP, 7);

  private static final Scenarios SCENARIOS =
      WorkerPreparationCodec.read(resource("scenarios.json"), Scenarios.class);
  private static final Assets ASSETS = WorkerPreparationCodec.read(resource("assets.json"), Assets.class);
  private static final List<String> LINES = new String(resource("readings.jsonl"), UTF_8).lines().toList();

  private static byte[] resource(String name) {
    try (var stream = RecoverySamples.class.getResourceAsStream("/group-temperature/v1/" + name)) {
      return Objects.requireNonNull(stream, name).readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static List<Step> steps(String branch) {
    var samples = new HashMap<Integer, Sample>();
    for (int i = 0; i < LINES.size(); i++) {
      var sample = WorkerPreparationCodec.read(LINES.get(i).getBytes(UTF_8), Sample.class);
      samples.put(SCENARIOS.positionByLine().get(i), sample);
    }
    var scenario = SCENARIOS.branches().stream().filter(b -> b.name().equals(branch)).findFirst().orElseThrow();
    return GroupTemperatureReference.calculate(ASSETS, samples, scenario);
  }

  static Partition partition(String version, String stage, String partition) {
    return new Partition(SPACE, RUN, new Identity(version), new Identity(stage), new Identity(partition));
  }

  static Permit owner(Partition partition, long epoch) {
    return new Permit(partition, epoch, new Identity("permit-" + epoch));
  }

  static Boundary start(Partition partition, long position) {
    return new Boundary(partition, 0, position, digest("initial-" + position));
  }

  static PackageDigest digest(String text) {
    return PackageDigest.ofBytes(text.getBytes(UTF_8));
  }

  static Trigger trigger(int alias) {
    int line = SCENARIOS.positionByLine().indexOf(alias);
    if (line < 0) throw new IllegalArgumentException("未知样本位置");
    return new Trigger(
        new Identity("pumps-1"), 0, 700L + line, new Identity("de"), new Identity(ASSETS.groupId()));
  }

  record Mean(String groupId, int meanC) {}

  static byte[] payload(String effect) {
    var mean = new Mean(ASSETS.groupId(), Integer.parseInt(effect.split("=")[1]));
    return WorkerPreparationCodec.write(mean).getBytes(UTF_8);
  }

  static ResultDelivery delivery(int alias, Target target, int ordinal, String effect) {
    var result = new Result(SPACE, RUN, new Identity("mean"), trigger(alias), new Identity("out"), ordinal);
    return new ResultDelivery(result, target, PackageDigest.ofBytes(payload(effect)));
  }

  record GroupState(Reading p101, Reading p102) {}

  static String delta(Step step) {
    return WorkerPreparationCodec.write(new GroupState(step.p101(), step.p102()));
  }

  static PartitionCommit frame(Boundary before, Permit writer, Step step) {
    var input = new Input(before.nextPosition(), before.nextPosition() + 1, trigger(step.position()),
        digest(LINES.get(SCENARIOS.positionByLine().indexOf(step.position()))));
    var targets = Map.of("A", A, "B", B);
    var outputs = step.effects().stream().map(effect ->
        delivery(step.position(), targets.get(effect.split("=")[0]), 0, effect)).toList();
    return new PartitionCommit(PartitionCommit.FORMAT, writer, before, before.commitSeq() + 1,
        input, digest(delta(step)), outputs);
  }

  /** 双方只交换规范 UTF-8 JSON，读方重新运行构造校验。 */
  static <T> T exchange(T value, Class<T> type) {
    var json = WorkerPreparationCodec.write(value);
    var copy = WorkerPreparationCodec.read(json.getBytes(UTF_8), type);
    assertEquals(value, copy);
    assertEquals(json, WorkerPreparationCodec.write(copy));
    return copy;
  }
}
