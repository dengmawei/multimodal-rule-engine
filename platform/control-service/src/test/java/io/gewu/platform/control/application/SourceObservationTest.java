package io.gewu.platform.control.application;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.plan.BackupObservation;
import io.gewu.platform.plan.BackupObservation.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SourceObservationTest {
  @Test void unavailableOrForeignWorkerCannotDisableBackupOrRefreshReception() {
    var observer = new SourceObservation((s, i) -> 100L, "host", query -> {
      if (query.spaceId().equals("other")) throw new IllegalStateException();
      return new BackupObservation(new Query("host", "plant", "rebuilt"), State.DISABLED, 101, null);
    });
    for (var space : new String[]{"plant", "other"}) {
      var report = observer.read(space, "source");
      assertFalse(report.containsKey("backup"));
      assertEquals(Map.of("state", "RECEIVING", "observedAtMillis", "100", "validUntilMillis", "60100"),
          report.get("reception"));
    }
  }

  @Test void backupEvidenceDoesNotImplyReception() {
    var observer = new SourceObservation((s, i) -> null, "host",
        query -> new BackupObservation(query, State.RETRYING, 120, 90L));
    var report = observer.read("plant", "source");
    assertFalse(report.containsKey("reception"));
    assertEquals(Map.of("state", "RETRYING", "observedAtMillis", "120", "validUntilMillis", "120120",
        "committedAtMillis", "90"), report.get("backup"));
    assertTrue(new SourceObservation((s, i) -> null, "", null).read("plant", "source").isEmpty());
  }
}
