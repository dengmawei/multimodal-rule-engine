package io.gewu.platform.control.application;

import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.ManagedRunLifecycle.Evidence;
import io.gewu.platform.control.application.PartitionAuthority.*;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.json.RuntimeJsonCodec;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 控制端单分区功能夹具。Mapper 保存正式写出的原文，重建应用对象时仅保留这些记录。 */
class PartitionRestartTest extends ManagedRunSample {
  private final RunTransferMapper mapper = mock(RunTransferMapper.class);
  private final Clock clock = Clock.fixed(Instant.ofEpochMilli(boundary), ZoneOffset.UTC);
  private String state = write(State.empty());
  private String intent;
  private String lease;

  PartitionRestartTest() throws Exception {
    when(mapper.lock(scope)).thenAnswer(call -> state);
    when(mapper.replace(eq(scope), anyString())).thenAnswer(call -> {
      state = call.getArgument(1);
      return 1;
    });
    when(mapper.pending(scope)).thenAnswer(call -> intent != null && attempt().outcome() == Outcome.UNKNOWN);
    when(mapper.latest(anyString())).thenAnswer(call -> intent);
    when(mapper.original(anyString(), anyString())).thenAnswer(call ->
        intent != null && attempt().candidate().frameDigest().value().equals(call.getArgument(1)) ? intent : null);
    doAnswer(call -> {
      intent = call.getArgument(3);
      return null;
    }).when(mapper).register(eq(scope), anyString(), anyString(), anyString());
    when(mapper.settle(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
      if (attempt().outcome() != Outcome.UNKNOWN) return 0;
      intent = call.getArgument(3);
      return 1;
    });
    when(mapper.lease(anyString())).thenAnswer(call -> lease);
    doAnswer(call -> {
      lease = call.getArgument(2);
      return null;
    }).when(mapper).issue(anyString(), anyLong(), anyString());
  }

  private Attempt attempt() { return read(intent.getBytes(UTF_8), Attempt.class); }

  private ManagedRunLifecycle reopen() {
    return new ManagedRunLifecycle(mapper, new TransactionTemplate(mock(PlatformTransactionManager.class)), this);
  }

  @Override public Evidence evidence(Command command, State current) {
    var prepared = super.evidence(command, current);
    if (command.operation() != MOVE) return prepared;

    // 搬移证明必须带回实际结算的原批及其输入位置，待查交付仍由独立日志持有。
    var record = attempt();
    assertEquals(Outcome.COMMITTED, record.outcome());
    var saved = prepared.restored().get(p0);
    var image = new Image(record.candidate(), record.afterPositions(), saved.format(), saved.checkpoint(),
        saved.inbox(), saved.delivery(), saved.cells(), saved.actions(), saved.alarms(), saved.windows(), true, false);
    var old = current.grants().get(0);
    var cut = new Cut(old.worker(), authority(old, image), image, null);
    return new Evidence(prepared.compiled(), prepared.sdk(), prepared.codec(), prepared.calendars(),
        prepared.reservation(), Map.of(p0, cut), Map.of(p0, image), prepared.restoreBytes());
  }

  private static void refused(String code, Runnable call) {
    assertEquals(code, assertThrows(Refused.class, call::run).getMessage());
  }

  @Test void onlySettledComputeCanMoveAndTheNewOwnerNeedsItsOwnDeliveryLease() {
    var runs = reopen();
    var old = runs.execute(actor, cmd("start", 0, START, "v1", 1)).state().grants().get(0);
    var owner = authority(old, old.origin());
    var control = new PartitionAuthority(runs, mapper, clock);
    var bindings = digest("frozen-target");
    control.issue(scope, owner, new Lease(first, 7, boundary + 1000, bindings));
    control.checkDelivery(scope, first, owner, 7, bindings);

    var target = new Target(id("http"), new Revision("1"), id("payload"), digest("result"));
    var result = new Result(node, id("out"), id("reading"), new Revision("1"), boundary, boundary, List.of(target));
    var calculation = new Calculation(old.origin().cells().get(0).key(), null, id("trigger"), List.of(result));
    var frame = new RuntimeCommit(2, owner.head(), old.epoch(), old.permit(), 1,
        List.of(new Input(id("in"), 0, 10, digest("input"))), codec, digest("state"),
        List.of(), List.of(calculation), List.of());
    var ref = new RuntimeJsonCodec().reference(frame);
    control.register(scope, first, owner, frame);

    // 在意向已登记、控制侧未收结论时重开。缺证不得换权、换批或改变输入前沿。
    var resumed = reopen();
    var partitions = new PartitionAuthority(resumed, mapper, clock);
    var pending = partitions.original(scope, first, owner, ref).orElseThrow();
    assertEquals(Outcome.UNKNOWN, pending.outcome());
    assertEquals("QUERY_ORIGINAL_COMMIT", resumed.execute(actor, cmd("blocked", 1, MOVE, "v1", 1)).result());
    refused("QUERY_ORIGINAL_COMMIT", () -> partitions.register(scope, first, owner, frame));
    refused("ATTEMPT_MISMATCH", () -> partitions.settle(scope, first, owner, new Lookup(2, ref, Outcome.UNKNOWN)));
    var other = new Boundary(ref.partition(), ref.ownerEpoch(), ref.commitSeq(), digest("other"));
    refused("ATTEMPT_MISMATCH", () -> partitions.settle(scope, first, owner, new Lookup(2, other, Outcome.COMMITTED)));
    assertEquals(pending, partitions.latest(scope, first, owner).orElseThrow());

    var proof = new Lookup(2, ref, Outcome.COMMITTED);
    partitions.settle(scope, first, owner, proof);
    var moved = resumed.execute(actor, cmd("move", 1, MOVE, "v1", 1));
    assertEquals("MOVE", moved.result());
    var current = moved.state().grants().get(0);
    var next = authority(current, current.origin());
    assertEquals(second, current.worker());
    assertEquals(2, current.epoch());
    assertTrue(current.origin().pendingDelivery());
    assertEquals(ref, next.head());
    assertEquals(Map.of(id("in"), 10L), next.nextPositions());

    // 原会话和冒用新许可的原身份均不能写。计算接管成功也不能沿用旧交付租约。
    refused("FENCED_WRITER", () -> partitions.register(scope, first, owner, frame));
    refused("FENCED_WRITER", () -> partitions.settle(scope, first, owner, proof));
    refused("FENCED_WRITER", () -> partitions.checkDelivery(scope, first, owner, 7, bindings));
    refused("FENCED_WRITER", () -> partitions.checkDelivery(scope, first, next, 7, bindings));
    refused("DELIVERY_LEASE_DENIED", () -> partitions.checkDelivery(scope, second, next, 7, bindings));
    refused("DELIVERY_LEASE_DENIED", () -> partitions.issue(scope, next, new Lease(second, 7, boundary + 1000, bindings)));
    partitions.issue(scope, next, new Lease(second, 8, boundary + 1000, bindings));
    partitions.checkDelivery(scope, second, next, 8, bindings);
    refused("DELIVERY_LEASE_DENIED", () -> partitions.checkDelivery(scope, second, next, 7, bindings));
    assertEquals(Outcome.COMMITTED, partitions.original(scope, second, next, ref).orElseThrow().outcome());
    Mockito.verify(mapper).register(eq(scope), anyString(), eq(ref.frameDigest().value()), anyString());
    Mockito.verify(mapper).settle(anyString(), eq(ref.frameDigest().value()), eq("COMMITTED"), anyString());
  }
}
