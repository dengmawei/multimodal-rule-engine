package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.MOVE;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.ManagedRunLifecycle.Evidence;
import io.gewu.platform.control.application.PartitionAuthority.Attempt;
import java.time.*;
import java.util.*;

/** 两种存储共用同一原批和搬移切点。计算结论由夹具提供，回读意向由具体存储负责。 */
abstract class PartitionRestartSample extends ManagedRunSample {
  final Clock clock = Clock.fixed(Instant.ofEpochMilli(boundary), ZoneOffset.UTC);
  final PackageDigest bindings = digest("frozen-target");

  PartitionRestartSample() throws Exception {}

  abstract Attempt attempt();

  static RuntimeCommit firstFrame(Grant old) {
    var owner = authority(old, old.origin());
    var target = new Target(id("http"), new Revision("1"), id("payload"), digest("result"));
    var result = new Result(node, id("out"), id("reading"), new Revision("1"), boundary, boundary, List.of(target));
    var calculation = new Calculation(old.origin().cells().get(0).key(), null, id("trigger"), List.of(result));
    return new RuntimeCommit(2, owner.head(), old.epoch(), old.permit(), 1,
        List.of(new Input(id("in"), 0, 10, digest("input"))), codec, digest("state"),
        List.of(), List.of(calculation), List.of());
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

  static void refused(String code, Runnable call) {
    assertEquals(code, assertThrows(Refused.class, call::run).getMessage());
  }
}
