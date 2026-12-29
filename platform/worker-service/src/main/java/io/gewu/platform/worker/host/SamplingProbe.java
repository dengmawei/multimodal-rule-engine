package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.SamplingChannel.*;
import io.gewu.platform.plan.SamplingChannel.Input;
import io.gewu.platform.worker.commit.DeliveryJournal;
import io.gewu.platform.worker.delivery.TargetDelivery;
import io.gewu.platform.worker.ingress.BranchTimeline;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 一轮有界接管的旁路索引。并发查询只读内存，不进分区锁，也不能推进计算或交付。 */
final class SamplingProbe {
  private final java.util.function.LongSupplier nanos;
  private long started;
  private String trace;

  void submitted(Authority owner, long submitting) {
    if (trace == null) return;
    var head = owner.head();
    org.slf4j.LoggerFactory.getLogger(getClass()).info(
        "resident-stage {} stage={} partition={} seq={} from={} through={}", trace,
        head.partition().stageId().value(), head.partition().partitionId().value(), head.commitSeq(),
        submitting, System.currentTimeMillis());
  }

  synchronized void trackHeads(String trace) { this.trace = trace; }

  synchronized List<Stage> heads() {
    return owners.values().stream().map(owner -> new Stage(owner.head(), next(owner), null)).toList();
  }

  SamplingProbe(java.util.function.LongSupplier nanos) { this.nanos = nanos; }

  synchronized long begin() {
    started = System.currentTimeMillis();
    return started;
  }

  private record Key(Boundary origin, int ordinal) {}
  private record Waiting(String object, String event, long since) {}
  private record Source(Input input, long time) {}

  private final Map<Identity, Authority> owners = new LinkedHashMap<>();
  private final Map<Identity, Map<Key, Waiting>> waiting = new HashMap<>();
  private final Map<DeliveryJournal.Binding, TargetDelivery> targets = new LinkedHashMap<>();
  private final Map<Boundary, Calculation> published = new HashMap<>();
  private final Map<SamplingEvent.Report, Source> originals = new HashMap<>();
  private final Map<Partition, Detail> details = new HashMap<>();

  synchronized void clear() {
    owners.clear();
    waiting.clear();
    targets.clear();
    published.clear();
    originals.clear();
    details.clear();
  }

  synchronized void attach(Authority owner) {
    owners.put(owner.head().partition().stageId(), owner);
  }

  synchronized void delivery(DeliveryJournal.Binding binding, TargetDelivery delivery) {
    targets.put(binding, delivery);
  }

  // 只从已提交交接入队，按原批和批内序号领取。定时器、空读、提交数都不是队列位置。
  synchronized void enqueue(Boundary head, int ordinal, Handoff route, Identity trigger) {
    var queue = waiting.computeIfAbsent(route.destinationStage(), key -> new LinkedHashMap<>());
    queue.putIfAbsent(new Key(head, ordinal),
        new Waiting(route.destinationKey().value().value(), trigger.value(), nanos.getAsLong()));
  }

  synchronized void dequeue(Transfer transfer) {
    var queue = waiting.get(transfer.route().destinationStage());
    if (queue != null) queue.remove(new Key(transfer.upstream(), transfer.ordinal()));
  }

  synchronized void committed(Authority owner, RuntimeCommit frame, SamplingKernel.Evaluation work,
                              BranchTimeline.Frame source, Role role) {
    attach(owner);
    if (trace != null) return;
    var head = owner.head();
    for (int i = 0; i < frame.handoffs().size(); i++) {
      var route = frame.handoffs().get(i);
      enqueue(head, i, route, frame.calculations().get(route.calculationIndex()).triggerId());
    }
    if (role == Role.SINK) published.put(head, frame.calculations().get(0));

    details.remove(head.partition());
    if (work.reading() == null) return;
    var report = work.reading().sample().reports().get(0);
    if (source != null) {
      var values = new TreeMap<String, Double>();
      for (var input : work.reading().inputs()) {
        if (!(input.event().payload().values().get("value") instanceof Float64Value value)) return;
        values.put(input.inputPortId(), value.value());
      }
      var event = frame.calculations().get(0).triggerId();
      var input = new Input(source.readingJson(), source.subject().value(), event.value(), values);
      originals.put(report, new Source(input, report.timestampMillis()));
      return;
    }

    var origin = originals.get(report);
    if (origin == null) return;
    if (role == Role.SINK) {
      remember(head, origin.input(), work.reading().inputs().get(0).event(), List.of());
    } else {
      for (var port : work.produced().values())
        for (var output : port)
          remember(head, origin.input(), output.event(), work.reading().inputs());
    }
  }

  // 只支持整报压差和显式成员列均温。未携带成员列或无法唯一定位原报时，保留阶段读数但不补造贡献。
  private void remember(Boundary head, Input trigger, EventRecord event,
                        List<io.gewu.platform.sdk.InputEvent> inputs) {
    var fields = event.payload().values();
    if (fields.get("dp") instanceof Float64Value dp && trigger.roles().keySet().equals(Set.of("inlet", "outlet"))) {
      details.put(head.partition(), new Detail(trigger, "dp", dp.value(), event.eventId().value(), List.of(trigger)));
    } else if (fields.get("mean") instanceof Float64Value mean && inputs.size() == 1
        && fields.get("participantCount") instanceof Int32Value count) {
      var members = new ArrayList<Input>();
      for (var column : inputs.get(0).event().payload().values().values()) {
        if (!(column instanceof ListValue list)) continue;
        for (var item : list.values()) {
          if (!(item instanceof ObjectValue row) || !(row.values().get("member") instanceof TextValue id)
              || !(row.values().get("value") instanceof Float64Value value)
              || !(row.values().get("at") instanceof TimestampValue at)
              || !new TextValue("VALID").equals(row.values().get("status"))) continue;
          var matches = originals.values().stream().filter(s -> s.time() == at.instant().toEpochMilli()
              && s.input().member().equals(id.value())
              && s.input().roles().equals(Map.of("temp", value.value()))).toList();
          if (matches.size() != 1) return;
          members.add(matches.get(0).input());
        }
      }
      if (!members.isEmpty() && members.size() == count.value())
        details.put(head.partition(), new Detail(trigger, "mean", mean.value(), event.eventId().value(), members));
    }
  }

  synchronized Detail detail(Boundary head) {
    return owners.get(head.partition().stageId()).head().equals(head) ? details.get(head.partition()) : null;
  }

  synchronized Snapshot snapshot(PackageDigest request) {
    var rows = new ArrayList<Pending>();
    for (var entry : owners.entrySet()) {
      var owner = entry.getValue();
      var queue = waiting.get(entry.getKey());
      if (queue == null || queue.isEmpty()) continue;
      var first = queue.values().iterator().next();
      long age = TimeUnit.NANOSECONDS.toMillis(nanos.getAsLong() - first.since());
      rows.add(new Pending(owner.head(), next(owner), first.object(), first.event(), queue.size(), age,
          null, null, 0, 0, 0));
    }
    targets.forEach((binding, delivery) -> {
      var observed = delivery.observe(binding);
      if (observed.oldest() == null) return;
      var item = published.get(observed.oldest().committed());
      if (item == null) return;
      var owner = owners.get(binding.partition().stageId());
      var status = observed.status();
      rows.add(new Pending(owner.head(), next(owner), item.key().value().value(), item.triggerId().value(),
          status.backlog().items(), observed.oldestMillis(), binding.targetId().value(),
          binding.bindingVersion().value(), status.inFlight().items(), status.unknown(), status.confirmed()));
    });
    return new Snapshot(request, started, System.currentTimeMillis(), rows);
  }

  private static long next(Authority owner) { return owner.nextPositions().get(new Identity("input")); }
}
