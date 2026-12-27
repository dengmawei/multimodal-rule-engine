package io.gewu.platform.worker.host;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SamplingGraphIT {
  @Test void exactMaterialAndRollback(@TempDir Path root) throws Exception {
    for (var temperature : new boolean[]{false, true}) {
      try (var fixture = new SamplingGraphFixture(root, new Identity("origin"), "run", temperature, false)) {
        fixture.corrupt = true;
        var failure = assertThrows(IOException.class, () -> fixture.open(1));
        assertEquals("WORKER_PACKAGE_DIGEST_MISMATCH", failure.getMessage());
        fixture.corrupt = false;
        try (var graph = fixture.open(1)) {
          assertEquals(fixture.partitions, graph.stages().stream().map(s -> s.permit().partition()).toList());
        }
        try (var contents = Files.list(root)) { assertEquals(0, contents.count()); }
      }
    }
  }
}
