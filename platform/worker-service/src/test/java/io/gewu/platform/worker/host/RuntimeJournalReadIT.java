package io.gewu.platform.worker.host;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.LogicalPartitionPlan;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.host.RuntimeSamplingStage.Binding;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 真实 Kafka、归档和原帧。控制权限与下游的业务回调为夹具，独立观察每次读取及撤权后的写入。 */
class RuntimeJournalReadIT {
  private static final byte[] DATA = {1, 2, 3};
  private static final PackageDigest HASH = PackageDigest.ofBytes(DATA);
  private static final CodecRef FORMAT = new CodecRef(HASH,
      new Manifest.Codec("value", "PUBLIC_VALUE_CODEC_V1", "sample.State", "1", new PackagePath("value.json")), HASH);

  private static Identity id(String value) { return new Identity(value); }
  private static Partition partition(String stage) {
    return new Partition(id("space"), id("run"), id("v1"), id(stage), id("p0"));
  }

  private RuntimeJournal journal(SchedulerKafka kafka, String name, RuntimeArchive archive,
                                 RuntimeJournal.Access access) throws Exception {
    var zero = new Boundary(partition(name), 0, 0, HASH);
    var origin = new Authority(zero, 1, id("writer"), Map.of(id("input"), 0L), FORMAT, null);
    return new RuntimeJournal(kafka.settings(), kafka.newLog(), archive, access, origin, origin, null);
  }

  private Boundary append(RuntimeJournal journal, String destination) {
    var before = journal.current();
    var key = new BusinessKey(id("asset"), id("pump"));
    long index = before.head().commitSeq();
    var frame = new RuntimeCommit(2, before.head(), 1, before.permitId(), index + 1,
        List.of(new Input(id("input"), index, index + 1, HASH)), FORMAT, HASH, List.of(),
        List.of(new Calculation(key, null, id("event"), List.of())),
        List.of(new Handoff(0, id(destination), id("p0"), key, HASH)));
    return journal.append(frame, DATA, target -> fail()).head();
  }

  @Test void oneCheckedReadPerFrameAndNoReservationAfterRevocation(@TempDir Path root) throws Exception {
    var archive = new RuntimeArchive(root, 65536);
    archive.retain(HASH, DATA);
    var first = mock(RuntimeJournal.Access.class);
    var second = mock(RuntimeJournal.Access.class);
    var output = mock(RuntimeJournal.Access.class);
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      try (var a = journal(kafka, "a", archive, first);
           var b = journal(kafka, "b", archive, second);
           var out = journal(kafka, "out", archive, output)) {
        assertTrue(a.readAfter(null, null).isEmpty());
        var skipped = append(a, "other");
        clearInvocations(first);
        var original = a.readAfter(null, null).orElseThrow();
        verify(first, times(1)).check(any());
        assertEquals(skipped, original.through());
        assertEquals(skipped, original.proof().requested());
        assertEquals(Outcome.COMMITTED, original.proof().outcome());
        assertEquals(skipped, new RuntimeJsonCodec().reference(original.frame()));

        var later = append(a, "out");
        var earlier = append(b, "out");
        assertTrue(a.readAfter(skipped, original.through()).isEmpty());
        assertEquals(later, a.readAfter(skipped, null).orElseThrow().proof().requested());
        var impostor = new Boundary(skipped.partition(), 1, 1, HASH);
        assertThrows(IllegalStateException.class, () -> a.readAfter(impostor, null));
        assertThrows(IllegalStateException.class, () -> a.readAfter(null, earlier));

        // 读取第一帧不能替下一帧沿用权利，即使仍在旧上界之内。
        doThrow(new SecurityException("FENCED_WRITER")).when(first).check(any());
        assertThrows(SecurityException.class, () -> a.readAfter(skipped, later));
        reset(first);
        selectAndRevoke(archive, a, b, out, second);
        verify(output, never()).reserve(any(), any());
        assertEquals(0, out.current().head().commitSeq());

        // 仅破坏本例临时归档，索引命中仍要校验原文字节。
        Files.write(root.resolve(skipped.frameDigest().value().substring(7)), DATA);
        assertEquals("ARCHIVE_CONTENT_INVALID", assertThrows(IllegalStateException.class,
            () -> a.readAfter(null, null)).getMessage());
      }
    }
  }

  private void selectAndRevoke(RuntimeArchive archive, RuntimeJournal a, RuntimeJournal b, RuntimeJournal out,
                               RuntimeJournal.Access second) {
    var target = RuntimeSamplingStage.address(partition("out"));
    var routes = mock(PartitionRoutes.class);
    when(routes.sources(target)).thenReturn(Set.of(RuntimeSamplingStage.address(partition("a")),
        RuntimeSamplingStage.address(partition("b"))));
    var layout = mock(LogicalPartitionPlan.class);
    when(routes.plan(any())).thenReturn(layout);
    var topology = mock(SamplingTopology.class);
    var kernel = spy(new SamplingKernel(target, topology, Set.of()));
    doReturn(ExecutionPlan.Role.OPERATOR).when(kernel).role();
    doReturn(new SamplingStage.State(Map.of(), List.of())).when(kernel).restore(any());
    var aEvent = mock(Event.class);
    var bEvent = mock(Event.class);
    when(topology.transferred(eq(0L), any(), any(), any())).thenAnswer(call -> {
      Transfer transfer = call.getArgument(1);
      return transfer.upstream().partition().equals(partition("a")) ? aEvent : bEvent;
    });
    when(topology.clock(aEvent)).thenReturn(20L);
    when(topology.clock(bEvent)).thenReturn(10L);
    var stage = new RuntimeSamplingStage(new Binding(out, archive, null, null), kernel, routes, HASH);
    stage.connect(List.of(new Binding(b, archive, null, null), new Binding(a, archive, null, null)));

    // a 的第一帧不发往本分区。第二帧和 b 竞争，必须选择时钟更早的 b，且业务回调后再次查证。
    doAnswer(call -> {
      assertSame(bEvent, call.getArgument(1));
      doThrow(new SecurityException("REVOKED_AFTER_READ")).when(second).check(any());
      return mock(SamplingKernel.Evaluation.class);
    }).when(kernel).evaluate(any(), any(), any());
    assertEquals("REVOKED_AFTER_READ", assertThrows(SecurityException.class, () -> stage.advance(100)).getMessage());
    verify(layout, times(3)).requireFrame(any());
    verify(kernel).evaluate(any(), same(bEvent), any());
  }
}
