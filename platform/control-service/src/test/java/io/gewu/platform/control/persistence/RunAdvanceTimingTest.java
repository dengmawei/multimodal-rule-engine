package io.gewu.platform.control.persistence;

import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class RunAdvanceTimingTest {
  @Test
  void recordsOnlyWhenEnabledAndSeparatesOuterCompletion(@TempDir Path workspace) throws Exception {
    assertNull(RunAdvanceTiming.start("disabled"));
    var recordingFile = workspace.resolve("run-lock.jfr");
    try (var recording = new Recording()) {
      recording.enable("io.gewu.RunAdvance");
      recording.start();
      var outer = RunAdvanceTiming.start("acceptKafkaBatch");
      assertNotNull(outer);
      finish(outer, true);
      finish(RunAdvanceTiming.start("readKafkaRunGate"), false);
      var failed = RunAdvanceTiming.start("issueKafkaTimeBatch");
      failed.beforeLock(true);
      failed.finish();
      recording.stop();
      recording.dump(recordingFile);
    }

    Map<String, RecordedEvent> events = RecordingFile.readAllEvents(recordingFile).stream()
        .filter(event -> event.getEventType().getName().equals("io.gewu.RunAdvance"))
        .collect(Collectors.toMap(event -> event.getString("operation"), event -> event));
    assertEquals(3, events.size());
    var outer = events.get("acceptKafkaBatch");
    assertTrue(outer.getBoolean("lockReadCompleted"));
    assertTrue(outer.getBoolean("newTransaction"));
    assertTrue(outer.getBoolean("rowFound"));
    assertTrue(outer.getBoolean("returnedNormally"));
    assertTrue(outer.getLong("lockingReadNanos") >= 0);
    assertTrue(outer.getLong("bodyNanos") >= 0);
    assertTrue(outer.getLong("completionNanos") >= 0);
    assertFalse(outer.hasField("lockStarted"));
    assertFalse(events.get("readKafkaRunGate").getBoolean("newTransaction"));
    assertEquals(0, events.get("readKafkaRunGate").getLong("completionNanos"));
    assertFalse(events.get("issueKafkaTimeBatch").getBoolean("lockReadCompleted"));
    assertFalse(events.get("issueKafkaTimeBatch").getBoolean("returnedNormally"));
  }

  private static void finish(RunAdvanceTiming timing, boolean newTransaction) {
    timing.beforeLock(newTransaction);
    timing.afterLock(true);
    timing.afterBody();
    timing.returnedNormally = true;
    timing.finish();
  }
}
