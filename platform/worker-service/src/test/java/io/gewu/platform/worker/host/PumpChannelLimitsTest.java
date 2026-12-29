package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只复现原协议的构造约束。占位身份不提交给控制端或 Worker，不产生准备、运行或交付权限。 */
class PumpChannelLimitsTest {
  private static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[]{1});
  private static final WorkerPreparation.IdentityProof HOST =
      new WorkerPreparation.IdentityProof("test", "fixture", DIGEST.value());
  private static final WorkerPreparation.Receipt SLOT = new WorkerPreparation.Receipt(
      "test-command", "test", "fixture", "test-run", DIGEST.value(), WorkerPreparation.Receipt.OPERATORS_PREPARED);

  private static SamplingChannel.Storage storage(int max) {
    return new SamplingChannel.Storage("plant", SLOT.runId(), DIGEST.value(), "test-cluster", "sample", 0, 1,
        "journal", "test-journal", 15000, null, max, 1048576);
  }

  private static List<SamplingChannel.Writer> writers(List<String> stages) throws Exception {
    var result = new ArrayList<SamplingChannel.Writer>();
    var format = EventStateCodec.format(DIGEST.value());
    for (var stage : stages) {
      var part = new RuntimeCommit.Partition(SPACE, id(SLOT.runId()), id("v1"), id(stage), id("p0"));
      result.add(new SamplingChannel.Writer(new RuntimeCommit.Boundary(part, 0, 0, DIGEST),
          1, id("test-only-" + stage), format, result.size(), 0));
    }
    return result;
  }

  @Test void twoMinutesCannotFitOneOriginalDispatch() throws Exception {
    assertEquals("INVALID_CHANNEL", assertThrows(IllegalArgumentException.class, () -> storage(33)).getMessage());
    var limits = storage(32);
    var windows = writers(List.of("source", "window", "equal"));
    var alarms = writers(AlarmPlan.IDS);
    var first = List.of(new EventChannel.Mark("P101", 25, 60000, 60004, "test-a"),
        new EventChannel.Mark("P102", 25, 60000, 60004, "test-b"));
    var proof = List.of(new AlarmChannel.Mark("P101", "D1", 0, 25, 60000, "test", "test-a"),
        new AlarmChannel.Mark("P102", "D2", 0, 25, 60000, "test", "test-b"));
    for (int count : List.of(33, 48, 50)) {
      assertEquals("INVALID_EVENT_CHANNEL", assertThrows(IllegalArgumentException.class, () ->
          new EventChannel.Start(HOST, SLOT, limits, windows, 200000, "test-topic", 1 + count, first)).getMessage());
      assertEquals("INVALID_ALARM_CHANNEL", assertThrows(IllegalArgumentException.class, () ->
          new AlarmChannel.Start(HOST, SLOT, limits, alarms, 200000, "test-topic", 1 + count, proof)).getMessage());
    }

    // 只隔离唯一性检查，不把相同位置当作真实第二窗证明。末位置仍在 32 报额度内。
    var two = new ArrayList<>(first);
    two.add(new EventChannel.Mark("P101", 25, 120000, 120004, "test-c"));
    assertEquals("INVALID_CUTOFF_PROOF", assertThrows(IllegalArgumentException.class, () ->
        new EventChannel.Start(HOST, SLOT, limits, windows, 200000, "test-topic", 25, two)).getMessage());
    assertEquals(first, new EventChannel.Start(HOST, SLOT, limits, windows, 200000, "test-topic", 25, first).marks());

    // 告警允许同成员的递增进度，不能据此推断窗口也能多次截止，或越过原跨度上限。
    var progressing = new ArrayList<>(proof);
    progressing.add(new AlarmChannel.Mark("P101", "D1", 0, 33, 80000, "test", "test-c"));
    progressing.add(new AlarmChannel.Mark("P102", "D2", 0, 33, 80000, "test", "test-d"));
    assertEquals(progressing, new AlarmChannel.Start(HOST, SLOT, limits, alarms,
        200000, "test-topic", 33, progressing).marks());
    progressing.add(new AlarmChannel.Mark("P101", "D1", 0, 33, 80000, "test", "test-e"));
    assertEquals("INVALID_MARKER", assertThrows(IllegalArgumentException.class, () ->
        new AlarmChannel.Start(HOST, SLOT, limits, alarms, 200000, "test-topic", 33, progressing)).getMessage());
  }
}
