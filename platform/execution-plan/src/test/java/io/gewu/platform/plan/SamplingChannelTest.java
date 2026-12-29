package io.gewu.platform.plan;

import io.gewu.platform.contracts.PackageDigest;
import org.junit.jupiter.api.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SamplingChannelTest {
  @Test void boundedRangeDoesNotExpandLegacyApproval() {
    var legacy = new SamplingChannel.Storage("plant", "run", PackageDigest.ofBytes(new byte[0]).value(),
        "cluster", "source", 0, 9, "journal", "log", 15000, null, 32, 1048576);
    String original = WorkerPreparationCodec.write(legacy);
    assertFalse(original.contains("endOffsetExclusive"));
    assertFalse(original.contains("resident"));
    assertFalse(legacy.continuous());
    assertThrows(RuntimeException.class, () -> WorkerPreparationCodec.read(
        (original.substring(0, original.length() - 1) + ",\"resident\":true}").getBytes(UTF_8),
        SamplingChannel.Storage.class));
    var range = original.substring(0, original.length() - 1) + ",\"endOffsetExclusive\":76}";
    var approved = WorkerPreparationCodec.read(range.getBytes(UTF_8), SamplingChannel.Storage.class);
    assertEquals(range, WorkerPreparationCodec.write(approved));
    assertFalse(approved.continuous());
    var resident = range.substring(0, range.length() - 1) + ",\"resident\":true}";
    var running = WorkerPreparationCodec.read(resident.getBytes(UTF_8), SamplingChannel.Storage.class);
    assertTrue(running.continuous());
    assertNull(running.validitySourceKey());
    var key = "a".repeat(64);
    var enabled = resident.substring(0, resident.length() - 1) + ",\"validitySourceKey\":\"" + key + "\"}";
    assertEquals(key, WorkerPreparationCodec.read(enabled.getBytes(UTF_8),
        SamplingChannel.Storage.class).validitySourceKey());
    for (var invalid : java.util.List.of(enabled.replace(key, key.toUpperCase()), enabled.replace(key, "abc"),
        enabled.replace("true", "false"), enabled.replace("null", "\"observer\""))) {
      assertThrows(RuntimeException.class, () -> WorkerPreparationCodec.read(
          invalid.getBytes(UTF_8), SamplingChannel.Storage.class));
    }
    assertEquals(resident, WorkerPreparationCodec.write(running));
    assertThrows(RuntimeException.class, () -> WorkerPreparationCodec.read(
        range.replace(":76}", ":9}").getBytes(UTF_8), SamplingChannel.Storage.class));
    assertThrows(RuntimeException.class, () -> WorkerPreparationCodec.read(
        range.replace(":32,", ":33,").getBytes(UTF_8), SamplingChannel.Storage.class));
  }
}
