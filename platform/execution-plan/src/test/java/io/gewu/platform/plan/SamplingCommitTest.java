package io.gewu.platform.plan;

import static io.gewu.platform.contracts.SamplingEvent.Policy.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.SamplingEvent.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.json.SamplingEventJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.json.SourceCatalogJsonCodec;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class SamplingCommitTest {
  private static final Identity SPACE = new Identity("plant-a");
  private static final Identity SOURCE = new Identity("pumps-1");
  private static final Identity PUMP = new Identity("P001");
  private static final Identity NODE = new Identity("pressure");
  private static final Identity IN = new Identity("inlet");
  private static final Identity OUT = new Identity("outlet");
  private static final Target A = new Target(new Identity("A"), new Revision("7"));
  private static final Target B = new Target(new Identity("B"), new Revision("1"));
  private static final SamplingEventJsonCodec CODEC = new SamplingEventJsonCodec();
  private static final SourceCatalogJsonCodec SOURCES = new SourceCatalogJsonCodec();

  private static DataStreamContract stream(long position) {
    // 固定单入口、单出口和双点三份声明。报文不能自行改变解析规则。
    var inlet = new PointField("properties.inlet", IN, ValueType.Primitive.FLOAT64, "MPa");
    var outlet = new PointField("properties.outlet", OUT, ValueType.Primitive.FLOAT64, "MPa");
    var fields = switch (Math.toIntExact(position)) {
      case 10, 14 -> List.of(inlet);
      case 11, 15 -> List.of(outlet);
      case 12, 13 -> List.of(inlet, outlet);
      default -> throw new IllegalArgumentException("unexpected fixture offset");
    };
    var name = fields.size() == 2 ? NODE : fields.get(0).pointCode();
    var ref = new StreamRef(SPACE, SOURCE, name, new Revision("1"), new Revision("1"));
    return new DataStreamContract(1, ref, fields);
  }

  private static String fixture(String name) throws IOException {
    try (var data = SamplingCommitTest.class.getResourceAsStream("/sampling/v1/" + name)) {
      return new String(Objects.requireNonNull(data, name).readAllBytes(), UTF_8);
    }
  }

  private static Rule rule(Policy policy) {
    return new Rule(new DeviceKey(new Source(SPACE, SOURCE), new Identity("D001")),
        PUMP, policy, Set.of(IN, OUT));
  }

  private static PackageDigest digest(String text) {
    return PackageDigest.ofBytes(text.getBytes(UTF_8));
  }

  private static Identity reference(String prefix, String domain, Object... fields) {
    return new Identity(prefix + "-" + PlanningFingerprint.of(domain, List.of(fields)).value().substring(7));
  }

  @Test void deliveryIdsStillMatchTheCanonicalWireAtNumericBoundaries() {
    var key = new Identity("A._:-" + "9".repeat(123));
    var target = new Target(key, new Revision("9".repeat(128)));
    for (long offset : List.of(0L, 9_007_199_254_740_993L, Long.MAX_VALUE)) {
      var trigger = new Trigger(SOURCE, Integer.MAX_VALUE, offset, IN, key);
      var result = new Result(SPACE, PUMP, NODE, trigger, OUT, Integer.MAX_VALUE);
      var delivery = new ResultDelivery(result, target, digest("body"));
      var attempt = new Attempt(target, delivery.effectId(), delivery.payloadDigest(), Long.MAX_VALUE);
      assertEquals(reference("trigger", "sampling-trigger-v1", SOURCE, Integer.MAX_VALUE, offset, IN, key),
          trigger.triggerId());
      assertEquals(reference("output", "business-output-v1", SPACE, PUMP, NODE, trigger.triggerId(), OUT,
          Integer.MAX_VALUE), result.outputId());
      assertEquals(reference("effect", "delivery-effect-v1", result.outputId(), key, target.bindingVersion()),
          delivery.effectId());
      assertEquals(reference("attempt", "delivery-attempt-v1", delivery.effectId(), Long.MAX_VALUE),
          attempt.attemptId());
    }
  }

  private static Permit owner(Partition partition, long epoch) {
    return new Permit(partition, epoch, new Identity("permit-" + epoch));
  }

  private static List<ResultDelivery> deliveries(Partition partition, Input input, String value) {
    var result = new Result(SPACE, partition.runScope(), NODE, input.trigger(), new Identity("out"), 0);
    return List.of(new ResultDelivery(result, A, digest(value)), new ResultDelivery(result, B, digest(value)));
  }

  private static SamplingReceipt confirm(SamplingCommit commit) {
    var frame = commit.frame();
    var head = frame.reference();
    var receipt = commit.confirmed(new Authority(head, frame.writer()), new Confirmation(head, head));
    return CODEC.readReceipt(CODEC.writeReceipt(receipt));
  }

  /** 逐报对账。样本只在成功提交后更新查重索引和待齐组，模拟重启时从原位置恢复。 */
  private static List<SamplingCommit> replay(Policy policy, List<String> expected) throws IOException {
    var partition = new Partition(SPACE, new Identity(policy == PER_REPORT ? "each" : "joined"),
        new Identity("v1"), NODE, new Identity("p0"));
    var head = new Boundary(partition, 0, 20, digest("initial"));
    var committed = new HashMap<Offset, Report>();
    var latest = new HashMap<Identity, BigDecimal>();
    var pending = Optional.<SamplingEvent>empty();
    var frames = new ArrayList<SamplingCommit>();
    var actual = new ArrayList<String>();
    var outputs = new HashSet<Identity>();
    for (var raw : fixture("reports.jsonl").lines().map(SOURCES::readRecord).toList()) {
      var stream = stream(raw.offset().position());
      var incoming = CODEC.report(stream, raw);
      var accepted = rule(policy).accept(incoming, Optional.ofNullable(committed.get(raw.offset())), pending);
      if (accepted.isEmpty()) {
        actual.add("replay");
        continue;
      }

      var event = CODEC.readEvent(CODEC.writeEvent(accepted.get()));
      var input = SamplingCommit.input(event, head.nextPosition(), head.nextPosition() + 1);
      for (var reading : SOURCES.parse(stream, raw)) {
        var number = (PublicValue.Float64Value) reading.value();
        latest.put(reading.field().pointCode(), BigDecimal.valueOf(number.value()));
      }
      var value = event.triggersCalculation() && latest.size() == 2
          ? latest.get(OUT).subtract(latest.get(IN)).setScale(2).toPlainString() : null;
      var writer = owner(partition, frames.isEmpty() ? 7 : 8);
      var frame = new PartitionCommit(PartitionCommit.FORMAT, writer, head, head.commitSeq() + 1,
          input, digest(raw.payload()), value == null ? List.of() : deliveries(partition, input, value));
      var commit = new SamplingCommit(event, frame);
      frame.requireAppend(new Authority(head, writer));

      head = frame.reference();
      frames.add(commit);
      committed.put(raw.offset(), incoming);
      pending = event.triggersCalculation() ? Optional.empty() : Optional.of(event);
      var receipt = confirm(commit);
      assertEquals(frames.size(), receipt.commitSeq());
      assertEquals(20 + frames.size(), receipt.nextPosition());
      assertEquals(value == null ? 0 : 1, receipt.outputIds().size());
      for (var output : receipt.outputIds()) assertTrue(outputs.add(output));
      actual.add(receipt.triggerId() == null ? "waiting" : value == null ? "empty" : value);
    }
    assertEquals(expected, actual);
    assertEquals(6, head.commitSeq());
    assertTrue(pending.isEmpty());
    return frames;
  }

  private static List<SamplingCommit> joined() throws IOException {
    return replay(COMPLETE_AT_TIME, List.of(
        "waiting", "replay", "0.70", "0.70", "replay", "0.70", "waiting", "0.70", "replay"));
  }

  @Test
  void oneReportOneTriggerAndEqualValuesAtNewPositionsSurvive() throws IOException {
    var frames = replay(PER_REPORT, List.of(
        "empty", "replay", "0.70", "0.70", "replay", "0.70", "0.70", "0.70", "replay"));
    var first = confirm(frames.get(0));
    assertNotNull(first.triggerId());
    assertTrue(first.outputIds().isEmpty());
    var same = confirm(frames.get(2));
    var fresh = confirm(frames.get(3));
    assertNotEquals(same.sampleGroupId(), fresh.sampleGroupId());
    assertNotEquals(same.triggerId(), fresh.triggerId());
    assertNotEquals(same.outputIds(), fresh.outputIds());
  }

  @Test
  void groupOrderIsStableAndWaitingCannotPublishOrSkipItsCommit() throws IOException {
    var frames = joined();
    var waiting = frames.get(0);
    var frame = waiting.frame();
    assertNull(confirm(waiting).triggerId());
    var invalid = new PartitionCommit(frame.format(), frame.writer(), frame.predecessor(), 1,
        frame.input(), frame.deltaDigest(), deliveries(frame.writer().partition(), frame.input(), "0.70"));
    assertThrows(IllegalArgumentException.class, () -> new SamplingCommit(waiting.event(), invalid));

    var group = frames.get(1).event();
    var reversed = new SamplingEvent(1, group.rule(), List.of(group.reports().get(1), group.reports().get(0)));
    assertEquals(CODEC.writeEvent(group), CODEC.writeEvent(reversed));
    assertEquals(frame.reference(), frames.get(1).frame().predecessor());
    assertThrows(IllegalArgumentException.class, () -> new SamplingCommit(group, frame));
  }

  @Test
  void lostCommitReplyAndHandoffRequireOriginalConfirmedFrame() throws IOException {
    var frames = joined();
    var commit = frames.get(1);
    var frame = commit.frame();
    var ref = frame.reference();
    var next = frames.get(2).frame().reference();
    var authority = new Authority(next, owner(ref.partition(), 9));
    assertThrows(IllegalStateException.class, () -> frame.requireAppend(authority));
    assertEquals(Action.PAUSE_AND_QUERY, frame.resolve(new Lookup(ref, Outcome.UNKNOWN),
        authority, frame.predecessor(), frame.input()));
    assertEquals(Action.RESTORE_COMMITTED, frame.resolve(new Lookup(ref, Outcome.COMMITTED),
        authority, frame.predecessor(), frame.input()));
    assertThrows(IllegalArgumentException.class, () -> commit.confirmed(authority, new Confirmation(ref, ref)));
    assertThrows(IllegalArgumentException.class, () -> commit.confirmed(authority, new Confirmation(next, next)));
    var restored = commit.confirmed(authority, new Confirmation(ref, next));
    assertEquals(confirm(commit), restored);
    assertEquals(8, restored.ownerEpoch());
  }

  @Test
  void independentEventsAndReceiptsCoverBothSidesOfHandoff() throws IOException {
    var frames = joined();
    for (int n = 1; n <= 2; n++) {
      var commit = frames.get(n - 1);
      assertEquals(CODEC.readEvent(fixture("event-" + n + ".json")), commit.event());
      assertEquals(CODEC.readReceipt(fixture("receipt-" + n + ".json")), confirm(commit));
    }

    var restored = CODEC.readEvent(fixture("event-1.json"));
    var complete = CODEC.readEvent(fixture("event-2.json"));
    var closed = restored.rule().accept(complete.reports().get(1), Optional.empty(), Optional.of(restored));
    assertEquals(complete, closed.orElseThrow());
  }

  @Test
  void independentIdentityVectorAndAttemptRecovery() throws IOException {
    var commit = joined().get(1);
    var receipt = confirm(commit);
    var frame = commit.frame();
    var a = frame.outbox().get(0);
    assertNotEquals(a.effectId(), frame.outbox().get(1).effectId());
    assertEquals("effect-d225bc6bf4f3cc824dbb21f10a472861b56e9e69ae841f7d36a669883fc9cff2", a.effectId().value());
    var current = owner(frame.writer().partition(), 9);
    var authority = new Authority(frame.reference(), current);
    var proof = new Confirmation(frame.reference(), authority.head());
    var bytes = "0.70".getBytes(UTF_8);
    var open = frame.reserveDelivery(authority, current, proof, a.pending(), bytes);
    assertEquals("attempt-01b1aaf52674d1ed2b90b64fd1a42924fe74076800d17991421f0a06a136003f",
        open.attempt().attemptId().value());
    assertSame(open, open.reconcile(new Inquiry(open.attempt(), Finding.UNKNOWN, null)));
    assertThrows(IllegalStateException.class, () -> frame.reserveDelivery(authority, current, proof, open, bytes));

    var excluded = new Inquiry(open.attempt(), Finding.NOT_APPLIED, null);
    var retry = frame.reserveDelivery(authority, current, proof, open.reconcile(excluded), bytes);
    assertEquals("attempt-4b2bec39a5fb7e39505bfa47611722dcdc55fd29fb6f7ff9d362d36074995018",
        retry.attempt().attemptId().value());
    assertEquals(a.effectId(), retry.attempt().effectId());
    assertThrows(IllegalArgumentException.class, () -> retry.reconcile(excluded));
    var applied = new Receipt(A, a.effectId(), a.payloadDigest(), new Identity("saved"));
    var ack = retry.reconcile(new Inquiry(retry.attempt(), Finding.APPLIED, applied));
    assertSame(ack, ack.acknowledge(applied));
    assertEquals(State.ACKNOWLEDGED, ack.state());
    assertEquals(receipt, confirm(commit));
  }
}
