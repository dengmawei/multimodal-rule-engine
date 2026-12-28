package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SamplingProbeTest {
  private static Identity id(String text) { return new Identity(text); }

  @Test void onlyActualHandoffsCountAndReadDoesNotDequeue() {
    var time = new AtomicLong();
    var probe = new SamplingProbe(time::get);
    probe.begin();
    var digest = PackageDigest.ofBytes(new byte[]{1});
    var format = new CodecRef(digest, new Manifest.Codec("sampling", "PUBLIC_VALUE_CODEC_V1",
        WorkerPreparationCodec.class.getName(), "2", new PackagePath("sampling.json")), digest);
    var stats = new Partition(id("plant"), id("run"), id("version"), id("stats"), id("p0"));
    var upstream = new Partition(id("plant"), id("run"), id("version"), id("group"), id("p0"));
    var before = new Boundary(stats, 1, 21, digest);
    var origin = new Boundary(upstream, 1, 999, digest);
    var key = new BusinessKey(id("pump"), id("G1"));
    var route = new Handoff(0, stats.stageId(), stats.partitionId(), key, digest);
    probe.attach(new Authority(before, 1, id("owner"), Map.of(id("input"), 17L), format, null));
    assertTrue(probe.snapshot(digest).pending().isEmpty());
    probe.enqueue(origin, 0, route, id("first"));
    time.set(6_000_000);
    probe.enqueue(origin, 0, route, id("first"));
    probe.enqueue(origin, 1, route, id("second"));
    time.set(11_000_000);

    var first = probe.snapshot(digest).pending().get(0);
    assertEquals(2, first.items());
    assertEquals(11, first.oldestMillis());
    assertEquals(17, first.next());
    assertEquals(before, first.head());
    assertEquals(first, probe.snapshot(digest).pending().get(0));

    probe.dequeue(new Transfer(2, origin, 0, key, id("first"), route));
    var second = probe.snapshot(digest).pending().get(0);
    assertEquals(1, second.items());
    assertEquals(5, second.oldestMillis());
    assertEquals("second", second.trigger());
    probe.dequeue(new Transfer(2, origin, 1, key, id("second"), route));
    assertTrue(probe.snapshot(digest).pending().isEmpty());
  }
}
