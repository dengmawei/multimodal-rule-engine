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
  private final PartitionJournal journal;
  private final IngressRun run;
  private long now;
  private long position;

  public ReportIngress() {
    var in = new Partition(id("plant"), id("run"), id("v1"), id("ingress"), id("read"));
    var plan = Subscription.timed(new Key(STREAM, PackageDigest.ofBytes(new byte[]{1}), id("report")),
        in, Map.of(0, 0L), target.stageId(), List.of(ROUTE));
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
    now = record.eventTime().instant().toEpochMilli();
    var event = new EventRecord(id("message-" + position), record, Map.of());
    String body = new EventRecordJsonCodec().encode(event);
    String raw = new tools.jackson.databind.json.JsonMapper().writeValueAsString(Map.of(
        "deviceId", "M01", "timestamp", now, "properties", Map.of("interval", body)));
    var request = run.request(0);
    assertTrue(request.commit(new Read(request.cursor(), request.cursor().from(), raw, now), b -> {}));
    return run.input(target, position++).orElseThrow();
  }

  public Event cutoff(long end) {
    long due = end + 300_000;
    now = due + 60_000;
    run.control(new BranchTimeline.Control(REF, BranchTimeline.Action.CUTOFF, List.of(), BRANCH, due, due), b -> {});
    return run.input(target, position++).orElseThrow();
  }

  public static List<InputEvent> decode(BranchTimeline.Frame frame) {
    var position = frame.reading().report().position();
    var raw = new String(PartitionUpdate.decode(frame.source()), UTF_8);
    var row = new DataStreamJsonCodec().parse(STREAM, position.partition(), position.position(), raw).get(0);
    return List.of(new InputEvent("in", new EventRecordJsonCodec().decode(((TextValue) row.value()).value())));
  }

  @Override public void close() { journal.close(); }
}
