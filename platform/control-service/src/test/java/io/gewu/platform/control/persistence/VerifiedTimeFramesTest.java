package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.TimeExecution.Material;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.ExecutionRound;
import io.gewu.platform.sdk.NodeRequirements;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VerifiedTimeFramesTest {
  @Test
  void identicalPersistedFrameReusesTheVerifiedObjectButChangedEvidenceIsRejected() {
    var frames = new VerifiedTimeFrames(8, 64 * 1024);
    var expected = marker("unit");
    var stored = Material.of("operation", expected, "watermark");
    var again = copy(stored, stored.frameDigest(), stored.payload(), stored.progressDeliveryId());
    var verified = frames.verify(stored);

    assertEquals(expected.reference(), verified.reference());
    assertEquals(stored.size(), verified.size());
    assertSame(verified, frames.verify(again));
    assertFrameMismatch(frames, copy(stored, stored.frameDigest(), stored.payload(), "other-cause"));
    assertFrameMismatch(frames, copy(stored, digest("other"), stored.payload(), stored.progressDeliveryId()));

    String noncanonical = stored.payload() + " ";
    assertFrameMismatch(frames, copy(stored, digest(noncanonical), noncanonical, stored.progressDeliveryId()));
    assertSame(verified, frames.verify(again));
  }

  @Test
  void boundsAndEvictionFallBackToVerifiedDatabaseBytes() {
    var first = Material.of("operation", marker("one"), "watermark");
    var second = Material.of("operation", marker("two"), "watermark");
    var bounded = new VerifiedTimeFrames(1, 64 * 1024);
    var old = bounded.verify(first);
    assertSame(old, bounded.verify(first));
    bounded.verify(second);
    var reloaded = bounded.verify(first);
    assertNotSame(old, reloaded);
    assertEquals(old.reference(), reloaded.reference());

    var limitedByPayload = new VerifiedTimeFrames(8, first.payload().length() - 1L);
    assertNotSame(limitedByPayload.verify(first), limitedByPayload.verify(first));
  }

  private static ExecutionFrame marker(String unit) {
    var binding = new ExecutionRound.Binding(new Identity("run"), new Identity("scope"), new Identity("stage"),
        new Identity(unit), new Identity("branch"), 1, new Identity("permit"), new PackageDigest(digest("spec")),
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1);
    var time = new TimestampValue(60, 0);
    var round = ExecutionRound.control(binding, 1, null, time,
        new ExecutionRound.Control(ExecutionRound.Kind.PUBLISH_WATERMARK, new Identity("watermark"), time, null));
    return ExecutionFrame.of(round, 1, List.of(), List.of(), List.of(),
        new ExecutionFrame.Progress(time, null, ExecutionFrame.WatermarkStep.NONE, null, null, false), List.of());
  }

  private static Material copy(Material row, String digest, String payload, String cause) {
    return new Material(row.operationId(), row.stageId(), row.unitId(), row.commitBranchId(), row.stateSeq(),
        row.triggerId(), digest, payload, cause);
  }

  private static String digest(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value();
  }

  private static void assertFrameMismatch(VerifiedTimeFrames frames, Material row) {
    assertEquals("TIME_EXECUTION_FRAME_EVIDENCE_MISMATCH",
        assertThrows(RunStartException.class, () -> frames.verify(row)).code());
  }
}
