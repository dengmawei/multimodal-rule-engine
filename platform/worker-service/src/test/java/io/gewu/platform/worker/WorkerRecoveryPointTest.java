package io.gewu.platform.worker;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class WorkerRecoveryPointTest {
  @Test void recoveryPointIsBoundToTheReplacementCommandAndCannotBeChangedByReplay() {
    String payload="{}";
    String planDigest=SampleRound.hash(payload);
    String spec=WorkerPreparation.fingerprint("graph","1",planDigest);
    var bindings=List.of(new WorkerPreparation.Binding("reference",planDigest,"1","attempt"));
    var legacy=new WorkerPreparation.Command("command","worker","session","space","run","scope","graph","1",spec,
        planDigest,payload,bindings);
    var restored=new WorkerPreparation.Command("command","worker","session","space","run","scope","graph","1",spec,
        planDigest,payload,bindings,new WorkerPreparation.RecoveryPoint(3,SampleRound.hash("confirmed prefix")));

    assertEquals(4,restored.firstSamplePosition());
    assertEquals(1,legacy.firstSamplePosition());
    assertNotEquals(legacy.digest(),restored.digest());
    var decoded=WorkerPreparationCodec.read(WorkerPreparationCodec.write(restored).getBytes(StandardCharsets.UTF_8),
        WorkerPreparation.Command.class);
    assertEquals(restored,decoded);
    assertThrows(IllegalArgumentException.class,() -> new WorkerPreparation.RecoveryPoint(257,planDigest));
  }

  @Test void stagePreparationPinsTheCommandToOneStageAndKeepsLegacyWireUnchanged() {
    String payload = "{}";
    String planDigest = SampleRound.hash(payload);
    String spec = WorkerPreparation.fingerprint("graph", "1", planDigest);
    var bindings = List.of(new WorkerPreparation.Binding("reference", planDigest, "1", "attempt"));
    var legacy = new WorkerPreparation.Command("command", "worker", "session", "space", "run", "scope",
        "graph", "1", spec, planDigest, payload, bindings);
    String legacyJson = WorkerPreparationCodec.write(legacy);
    assertFalse(legacyJson.contains("selectedStageId"));
    String a = legacyJson.replaceFirst("^\\{", "{\"selectedStageId\":\"stage-a\",");
    String b = legacyJson.replaceFirst("^\\{", "{\"selectedStageId\":\"stage-b\",");
    var first = WorkerPreparationCodec.read(a.getBytes(StandardCharsets.UTF_8), WorkerPreparation.Command.class);
    var second = WorkerPreparationCodec.read(b.getBytes(StandardCharsets.UTF_8), WorkerPreparation.Command.class);

    assertNotEquals(legacy.digest(), first.digest());
    assertNotEquals(first.digest(), second.digest());
    assertEquals(first, WorkerPreparationCodec.read(WorkerPreparationCodec.write(first).getBytes(StandardCharsets.UTF_8),
        WorkerPreparation.Command.class));
  }
}
