package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.host.PartitionScheduler.Event;
import io.gewu.platform.worker.ingress.SharedIngress.*;
import java.time.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 本地受控来源，把完整区间信封作为字符串测点送过真实入口。授权、时钟和日志为试验夹具。 */
public final class ReportIngress implements AutoCloseable {
  private static Identity id(String name) { return new Identity(name); }
  private static final Identity POINT = id("interval"), BRANCH = id("shift");
  private static final StreamRef REF = new StreamRef(id("plant"), id("meter"), id("events"),
      new Revision("1"), new Revision("1"));
  private static final DataStreamContract STREAM = new DataStreamContract(1, REF,
      List.of(new PointField("properties.interval", POINT, ValueType.Primitive.STRING, "json")));
  public static final IngressBranch ROUTE = new IngressBranch(REF, BRANCH, id("M01"), RuntimeWindow.Policy.TIMELY,
      RuntimeWindow.ProgressSource.NONE, 0, 86_400_000, List.of(
          new IngressBranch.Input(new IngressBranch.Lane(0, id("M01")), List.of(POINT))));
  private final Partition target = new Partition(id("plant"), id("run"), id("v1"), id("stage"), id("p0"));
  public final IngressBranch branch;
  private final IngressBranch.Lane lane;
  private final DataStreamContract stream;
  private long proof;
  private final PartitionJournal journal;
  private final IngressRun run;
  private long now;
  private long position;

  public ReportIngress() {
    this(ROUTE, 0);
  }

  public ReportIngress(Identity source, int partition, long first, Identity device, Identity subject,
                       Identity node, boolean strict, long validity) {
    this(new IngressBranch(new StreamRef(id("plant"), source, id("events"), new Revision("1"), new Revision("1")),
        node, subject, strict ? RuntimeWindow.Policy.STRICT : RuntimeWindow.Policy.TIMELY,
        strict ? RuntimeWindow.ProgressSource.VERIFIED_MARKER : RuntimeWindow.ProgressSource.NONE,
        0, validity, List.of(new IngressBranch.Input(new IngressBranch.Lane(partition, device), List.of(POINT)))), first);
  }

  private ReportIngress(IngressBranch branch, long first) {
    this.branch = branch;
    lane = branch.inputs().get(0).lane();
    stream = new DataStreamContract(1, branch.stream(), STREAM.fields());
    var in = new Partition(id("plant"), id("run"), id("v1"), id("ingress"), id("read"));
    var plan = Subscription.timed(new Key(stream, PackageDigest.ofBytes(new byte[]{1}), id("report")),
        in, Map.of(lane.partition(), first), target.stageId(), List.of(branch));
    var permit = new Permit(in, 1, id("permit"));
    journal = new InMemoryJournal().open(plan.start(), plan.version(), permit);
    run = new IngressRun(plan, (s,r,v,t,k) -> target.partitionId(), (s,p) -> {}, permit, journal,
        (s,p,c) -> {}, new Clock() {
          @Override public ZoneId getZone() { return ZoneOffset.UTC; }
          @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
          @Override public Instant instant() { return Instant.ofEpochMilli(now); }
        });
  }

  public Event accept(OutputRecord record) {
    var event = new EventRecord(id("message-" + position), record, Map.of());
    return accept(event, record.eventTime().instant().toEpochMilli(), run.next().get(lane.partition()));
  }

  /** 原位重读不得生成新交接。同位置换原文或改变首次接收时间必须拒绝。 */
  public Event accept(EventRecord event, long received, long offset) {
    assertTrue(received >= now, "接管时钟倒退");
    now = received;
    String body = new EventRecordJsonCodec().encode(event);
    String raw = new tools.jackson.databind.json.JsonMapper().writeValueAsString(Map.of(
        "deviceId", lane.device().value(), "timestamp", event.eventTime().instant().toEpochMilli(),
        "properties", Map.of("interval", body)));
    var request = run.request(lane.partition());
    assertEquals(offset, request.cursor().from());
    var read = new Read(request.cursor(), offset, raw, received);
    assertTrue(request.commit(read, b -> {}));
    assertFalse(request.commit(read, b -> fail("重复提交")));
    assertEquals("INGRESS_SOURCE_CONFLICT", assertThrows(IllegalStateException.class, () ->
        request.commit(new Read(request.cursor(), offset, raw + " ", received), b -> fail())).getMessage());
    assertEquals("INGRESS_SOURCE_CONFLICT", assertThrows(IllegalStateException.class, () ->
        request.commit(new Read(request.cursor(), offset, raw, received + 1), b -> fail())).getMessage());
    var result = next();
    var frame = BranchTimeline.Frame.decode(result.source());
    assertEquals(branch.stream(), frame.reading().report().position().stream());
    assertEquals(lane.device(), frame.reading().report().deviceId());
    assertEquals(offset, result.trigger().offset());
    assertEquals(received, frame.reading().firstReceivedAtMillis());
    assertEquals(event, decode(frame).get(0).event());
    return result;
  }

  private Event next() {
    var event = run.input(target, position++).orElseThrow();
    var frame = BranchTimeline.Frame.decode(event.source());
    assertEquals(position, frame.takeoverSeq());
    assertEquals(now, frame.recordedAtMillis());
    return event;
  }

  public Event advance(long watermark, long received) {
    assertTrue(received >= now);
    now = received;
    var prefix = new BranchTimeline.Proof(lane, ++proof, run.next().get(lane.partition()), watermark);
    run.control(new BranchTimeline.Control(branch.stream(), BranchTimeline.Action.PROGRESS, List.of(prefix),
        null, null, null), b -> {});
    return next();
  }

  public Event cutoff(long end) {
    long due = end + 300_000;
    return seal(due, due + 60_000);
  }

  public Event seal(long due, long received) {
    assertTrue(received >= now);
    now = received;
    run.control(new BranchTimeline.Control(branch.stream(), BranchTimeline.Action.CUTOFF, List.of(),
        branch.branchId(), due, due), b -> {});
    return next();
  }

  public static List<InputEvent> decode(BranchTimeline.Frame frame) {
    var position = frame.reading().report().position();
    var raw = new String(PartitionUpdate.decode(frame.source()), UTF_8);
    var parser = new DataStreamContract(1, position.stream(), STREAM.fields());
    var row = new DataStreamJsonCodec().parse(parser, position.partition(), position.position(), raw).get(0);
    return List.of(new InputEvent("in", new EventRecordJsonCodec().decode(((TextValue) row.value()).value())));
  }

  @Override public void close() { journal.close(); }
}
