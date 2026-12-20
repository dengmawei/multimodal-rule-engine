package io.gewu.platform.worker.ingress;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.worker.ingress.PointHandoff.*;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PointHandoffTest {
  private final Path fixtures = Path.of("../build-verification/src/test/resources");
  private final List<String> data = Files.readAllLines(fixtures.resolve("group-temperature/v1/readings.jsonl"));
  private final PointRouter router;
  private final Progress initial;
  private final Map<Integer, Long> ends = Map.of(0, 104L);

  PointHandoffTest() throws Exception {
    var space = new Identity("plant-a");
    var group = new Identity("G1");
    var ref = new SnapshotRef(space, group, new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    var json = Files.readString(fixtures.resolve("point-contracts/v1/snapshot-1.json"));
    router = new PointRouter(List.of(new PointRouter.Selection(json, ref, 15_000)),
        new ReadScope(space, Set.of(group)));
    initial = Progress.initial(new Identity("run"), router.planDigest(), Map.of(0, 100L));
  }

  private KafkaPointReader.Prefix row(long offset, int index) {
    var message = router.parse(0, offset, data.get(index));
    return new KafkaPointReader.Prefix(ends, List.of(message.source()), List.of(message));
  }

  @Test void inputOwnershipAndOutputRetryAreBoundToOriginalPosition() {
    var first = initial.receive(router, row(100, 0), false);
    assertEquals(first, initial.receive(router, row(100, 0), false));
    assertThrows(IllegalStateException.class, () -> first.receive(router, row(101, 1), false));
    assertThrows(IllegalStateException.class, () -> first.calculate(router));
    var wait = first.associate(router);
    assertEquals(Stage.OUTPUT, wait.stage());
    assertTrue(wait.means().isEmpty());
    assertTrue(wait.output(router).groups().get(0).mean().isEmpty());
    var ready = wait.acknowledge(first.pending().id());
    assertThrows(IllegalStateException.class, () -> ready.receive(router, row(100, 0), false));

    var next = ready.receive(router, row(102, 1), true).associate(router);
    assertEquals(Map.of(0, 104L), next.next());
    assertEquals(2, next.groups().get("G1").sequence());
    var out = next.calculate(router);
    assertEquals(Map.of("G1", 1L), out.means());
    assertThrows(IllegalStateException.class, () -> out.acknowledge(first.pending().id()));
    assertEquals(25, out.output(router).groups().get(0).mean().orElseThrow());
    assertEquals(out.output(router), out.output(router));
    assertThrows(IllegalStateException.class, () -> out.calculate(router));
  }

  @Test void damagedOrUnrelatedStateCannotBeUsedAsAnEmptyRun(@TempDir Path directory) throws Exception {
    try (var store = new PointCheckpoint(directory)) {
      assertThrows(NoSuchFileException.class, () -> store.open(initial, true));
      assertEquals(initial, store.open(initial, false));
      assertThrows(OverlappingFileLockException.class, () -> new PointCheckpoint(directory));
      assertThrows(FileAlreadyExistsException.class, () -> store.open(initial, false));
      assertThrows(IllegalStateException.class, () -> store.open(
          Progress.initial(new Identity("other"), initial.plan(), initial.starts()), true));
      assertThrows(IllegalStateException.class, () -> store.open(
          Progress.initial(initial.run(), PackageDigest.ofBytes(new byte[1]), initial.starts()), true));
      assertThrows(IllegalStateException.class, () -> store.open(
          Progress.initial(initial.run(), initial.plan(), Map.of(0, 99L)), true));
      var file = directory.resolve("progress.json");
      var text = Files.readString(file);
      var damaged = text.replaceFirst("sha256:[0-9a-f]{64}", "sha256:" + "0".repeat(64));
      Files.writeString(file, damaged);
      assertThrows(IllegalStateException.class, () -> store.open(initial, true));
    }
  }

  @Test void interruptedReplacementKeepsTheLastCompleteOwner(@TempDir Path directory) throws Exception {
    var batch = initial.receive(router, row(100, 0), false);
    try (var store = new PointCheckpoint(directory)) {
      store.open(initial, false);
      store.save(batch);
      Files.writeString(directory.resolve("progress.tmp"), "truncated");
    }
    try (var store = new PointCheckpoint(directory)) {
      assertEquals(batch, store.open(initial, true));
      var wait = batch.associate(router);
      var second = wait.acknowledge(batch.pending().id()).receive(router, row(101, 1), false);
      var output = second.associate(router).calculate(router);
      store.save(output);
      assertEquals(output.output(router), store.open(initial, true).output(router));
    }
  }
}
