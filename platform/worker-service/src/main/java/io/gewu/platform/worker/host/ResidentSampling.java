package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.PartitionCommit.Partition;
import io.gewu.platform.plan.SamplingChannel.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.DeliveryEndpoint;
import io.gewu.platform.worker.delivery.PointEndpoint;
import io.gewu.platform.worker.delivery.TargetDelivery;
import io.gewu.platform.worker.host.RuntimeSamplingStage.Binding;
import io.gewu.platform.worker.ingress.SharedKafkaReader;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;

/** 同一代只装配一次。计算线程独占入口和各分区，交付线程按冻结绑定各自领取。 */
final class ResidentSampling {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ResidentSampling.class);
  private final Start start;
  private final PackageDigest digest;
  private final ResidentJob job;
  private final SamplingProbe probe;
  private final SamplingPump.Inlet inlet;
  private final SharedKafkaReader reader;
  private final Collection<RuntimeSamplingStage> stages;
  private final Map<Partition, DeliveryJournal.Binding> sinks;
  private final Map<Partition, Binding> lanes;
  private final PointSubscription subscriber;
  private final PointEndpoint point;
  private final Consumer<PartitionBatch> retain;
  private final Runnable capacity;
  private final ResidentValidity validity;
  private volatile Point observed;
  private volatile long pointSettled = -1;
  private long empty;
  private long next;
  private Long ready;

  ResidentSampling(Start start, ResidentJob job, SamplingProbe probe, SamplingPump.Inlet inlet,
                   SharedKafkaReader reader, Collection<RuntimeSamplingStage> stages,
                   Map<Partition, DeliveryJournal.Binding> sinks, Map<Partition, Binding> lanes,
                   PointSubscription subscriber, PointEndpoint point,
                   Consumer<PartitionBatch> retain, Runnable capacity, ResidentValidity validity) {
    this.start = start;
    this.digest = start.digest();
    this.job = job;
    this.probe = probe;
    this.inlet = inlet;
    this.reader = reader;
    this.stages = stages;
    this.sinks = sinks;
    this.lanes = lanes;
    this.subscriber = subscriber;
    this.point = point;
    this.retain = retain;
    this.capacity = capacity;
    this.validity = validity;
  }

  private void pause(int millis) {
    LockSupport.parkNanos(millis * 1_000_000L);
    if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("WORKER_RUNTIME_DRAINING");
  }

  private List<Destination> targets() {
    var targets = new ArrayList<Destination>();
    sinks.forEach((id, target) -> {
      var row = lanes.get(id).delivery().observe(target);
      var s = row.status();
      targets.add(new Destination(target.targetId().value(), target.bindingVersion().value(),
          s.backlog().items(), s.backlog().bytes(), s.inFlight().items(), s.active(), s.unknown(),
          s.confirmed(), row.oldestMillis(), s.backlog().items() >= start.storage().maxRecords()
              || s.backlog().bytes() >= 1048576));
    });
    return targets;
  }

  void lastKnown() {
    if (ready != null) publish(Phase.STOPPING);
  }

  private void publish(Phase phase) {
    job.publish(snapshot(phase), validity == null ? null : validity.report());
  }

  private Resident snapshot(Phase phase) {
    var pointView = observed;
    return new Resident(digest, start.segment().number(), phase, ready, System.currentTimeMillis(),
        next, empty, probe.heads(), targets(), pointView);
  }

  /** 从入口原批取末条真实 offset，不能把 commitSeq、分支条数或预取游标当 Kafka 位点。 */
  private Seal seal(List<Settlement> deliveries) {
    var head = inlet.journal().recoveryHead(inlet.permit());
    Long last = null;
    if (head.commitSeq() > 0) {
      var steps = inlet.journal().committed(head.commitSeq()).steps();
      var tail = steps.get(steps.size() - 1);
      if (tail.kind() != PartitionBatch.Kind.INPUT
          || tail.trigger().sourcePartition() != start.storage().sourcePartition())
        throw new IllegalStateException("CHANNEL_PREFIX_MISMATCH");
      last = tail.trigger().offset();
    }
    long expected = last == null ? start.storage().startOffset() : Math.incrementExact(last);
    if (expected != next || next != inlet.ingress().next().get(start.storage().sourcePartition()))
      throw new IllegalStateException("CHANNEL_PREFIX_MISMATCH");
    return new Seal(head, last, deliveries);
  }

  boolean run() throws InterruptedException {
    try (var ignored = new LaneCost("compute", null, null)) {
      return consume();
    }
  }

  /** 每代只在本线程关账时汇总操作类别，交付与计算会重叠，不能相加当作端到端耗时。 */
  private final class LaneCost implements AutoCloseable {
    private final String lane;
    private final long started = System.nanoTime();
    private final SamplingCost cost = SamplingCost.begin();

    LaneCost(String role, Partition partition, DeliveryJournal.Binding target) {
      lane = role + (partition == null ? "" : " stage=" + partition.stageId().value()
          + " partition=" + partition.partitionId().value() + " target=" + target.targetId().value()
          + " revision=" + target.bindingVersion().value());
    }

    public void close() {
      cost.close();
      LOG.info("resident-cost {} lane={} elapsedUs={} calls={} callbackUs={}{}",
          job.trace(), lane, (System.nanoTime() - started) / 1000, cost.calls(), cost.callbackUs(), cost.breakdown());
    }
  }

  private boolean consume() throws InterruptedException {
    var storage = start.storage();
    next = inlet.ingress().next().get(storage.sourcePartition());
    var prefix = seal(List.of());
    if (subscriber != null) {
      var progress = subscriber.receipt(point.stream()).progress();
      LOG.info("resident-cut {} seq={} digest={} startAfter={} confirmed={} initial={}",
          job.trace(), progress.initial().at().commitSeq(), progress.initial().at().frameDigest().value(),
          progress.initial().startAfter(), progress.confirmed(), progress.initial().state());
      readPoint();
    }

    var tasks = new ArrayList<Runnable>();
    sinks.forEach((id, target) -> {
      lanes.get(id).receipts().requireWriter();
      tasks.add(() -> {
        try (var ignored = new LaneCost("delivery", id, target)) {
          deliver(id, target);
        }
      });
    });
    if (tasks.size() != start.writers().stream().filter(w -> w.deliveryEpoch() > 0).count())
      throw new IllegalStateException("GRAPH_DELIVERY_MISMATCH");
    job.startTargets(tasks, () -> {
      capacity.run();
      stages.forEach(RuntimeSamplingStage::current);
      ready = System.currentTimeMillis();
      if (!job.ready(snapshot(next == storage.endOffsetExclusive() ? Phase.DRAINING : Phase.READY))) {
        ready = null;
        return;
      }
      LOG.info("resident-ready {} at={} ingress={} digest={} next={} heads={}",
          job.trace(), ready, prefix.ingress().commitSeq(), prefix.ingress().frameDigest().value(),
          next, WorkerPreparationCodec.write(probe.heads().stream().map(row -> List.of(
              row.head().partition().stageId().value(), row.head().partition().partitionId().value(),
              row.head().commitSeq(), row.head().frameDigest().value(), row.next())).toList()));
    });

    // 先清已持久接管、尚未算完的原帧。每次只收一条，新输入不能跳过旧积压。
    boolean pending = true;
    while (!job.stopping()) {
      capacity.run();
      boolean end = next == storage.endOffsetExclusive();
      publish(end ? Phase.DRAINING : Phase.READY);
      var rows = targets();
      if (validity != null && !pending && !job.stopping()) validity.tick(next, reader);
      if (rows.stream().anyMatch(Destination::blocked) && (validity == null || !pending)) {
        inlet.ingress().next();
        pause(50);
        continue;
      }
      if (pending) {
        try {
          pending = advance();
        } catch (TargetDelivery.Full full) {
          if (targets().stream().noneMatch(t -> t.backlog() > 0)) throw full;
          pause(25);
        }
        continue;
      }
      if (end) {
        if (rows.stream().allMatch(t -> t.backlog() == 0 && t.active() == 0 && t.inFlight() == 0)
            && pointDrained(rows) && (validity == null || validity.drained())) return true;
        inlet.ingress().next();
        pause(50);
        continue;
      }

      var request = inlet.ingress().request(storage.sourcePartition());
      if (job.stopping()) break;
      var record = reader.poll(request, Duration.ofMillis(150));
      if (job.stopping()) break;
      if (record.isEmpty()) {
        empty++;
        continue;
      }
      var row = record.get();
      if (row.offset() >= storage.endOffsetExclusive()) throw new IllegalStateException("CHANNEL_END_GAP");
      long before = System.currentTimeMillis();
      if (!request.commit(row, retain)) throw new IllegalStateException("INGRESS_NOT_COMMITTED");
      next = inlet.ingress().next().get(storage.sourcePartition());
      if (next != Math.incrementExact(row.offset())) throw new IllegalStateException("CHANNEL_PREFIX_MISMATCH");
      LOG.info("resident-ingress {} offset={} append={} from={} through={}",
          job.trace(), row.offset(), row.firstReceivedAtMillis(), before, System.currentTimeMillis());
      pending = true;
    }
    return false;
  }

  private boolean advance() {
    boolean advanced = false;
    long through = System.currentTimeMillis();
    for (var stage : stages) {
      if (job.stopping()) break;
      advanced |= stage.advance(through).isPresent();
    }
    return advanced;
  }

  private boolean pointDrained(List<Destination> rows) {
    if (subscriber == null) return true;
    var route = start.outputs().get(0);
    return rows.stream().anyMatch(row -> route.target().value().equals(row.target())
        && route.binding().value().equals(row.revision()) && row.confirmed() == pointSettled);
  }

  /** 不明始终在原目标查原尝试。等待 HTTP 时不持其他目标的调度锁。 */
  private void deliver(Partition id, DeliveryJournal.Binding target) {
    var delivery = lanes.get(id).delivery();
    boolean writesPoint = start.outputs().stream().anyMatch(output -> output.stage().equals(id.stageId()));
    if (writesPoint && !job.stopping()) updatePoint(delivery.observe(target).status().confirmed());
    while (!job.stopping()) {
      var status = delivery.observe(target).status();
      if (status.backlog().items() == 0) {
        if (writesPoint && due()) updatePoint(status.confirmed());
        pause(15);
        continue;
      }
      var operation = status.unknown() == 0 ? TargetDelivery.Operation.SEND : TargetDelivery.Operation.LOOKUP;
      capacity.run();
      if (job.stopping()) return;
      long before = System.currentTimeMillis();
      var result = delivery.poll(target, operation);
      long through = System.currentTimeMillis();
      if (result.isEmpty()) throw new IllegalStateException("DELIVERY_SCAN_NOT_CAUGHT_UP");
      var attempt = result.get().attempt();
      LOG.info("resident-delivery {} stage={} partition={} target={} revision={} seq={} operation={} from={} through={} finding={}",
          job.trace(), id.stageId().value(), id.partitionId().value(), target.targetId().value(),
          target.bindingVersion().value(), attempt.committed().commitSeq(), operation, before, through,
          result.get().evidence().finding());
      // 已证未生效的迟到点不能冒充确认，原责任继续占额，停领后只保留原尝试供查证。
      if (writesPoint && result.get().evidence().finding() == DeliveryEndpoint.Finding.NOT_APPLIED)
        throw new IllegalStateException("POINT_EXPIRED_NOT_APPLIED");
      var after = delivery.observe(target).status();
      if (writesPoint && !job.stopping()) updatePoint(after.confirmed());
      if (after.unknown() > 0) pause(250);
    }
  }

  private boolean due() {
    var row = observed;
    return row != null && row.sampleTime() != null && pointSettled < 0
        && !Instant.now().isBefore(Instant.parse(row.sampleTime()).plusMillis(start.storage().validMillis()));
  }

  private void updatePoint(long confirmed) {
    pointSettled = -1;
    readPoint();
    if (due() && !job.stopping()) {
      capacity.run();
      if (!job.stopping() && point.expire(Instant.now())) readPoint();
    }
    // EXPIRED 的时钟投影本身不能确认到期。只有订阅原批里的失效事件才能结束排空。
    if (pointInvalid || observed.position() == 0 && confirmed == 0) pointSettled = confirmed;
  }

  private boolean pointInvalid;

  private void readPoint() {
    PointSubscription.Progress progress;
    do {
      progress = subscriber.poll(point.stream(), 128);
      if (!progress.equals(subscriber.receipt(point.stream()).progress()))
        throw new IllegalStateException("POINT_GAP");
    } while (progress.confirmed() < progress.head());
    var readerId = new Identity(start.storage().subscriber());
    var now = Instant.now();
    var current = point.stream().initialize(progress.route().point(), readerId, progress.at(), now);
    if (current.startAfter() != progress.confirmed()) throw new IllegalStateException("POINT_GAP");
    if (progress.confirmed() > 0) {
      var last = point.stream().read(progress.route().point(), readerId, progress.at(),
          progress.confirmed() - 1, 1).events().get(0);
      if (last.position() != progress.confirmed()) throw new IllegalStateException("POINT_GAP");
      pointInvalid = last.invalidReason() != null;
      LOG.info("resident-point {} target={} position={} sample={} effective={} expires={} reason={} state={} observed={}",
          job.trace(), start.outputs().get(0).target().value(), last.position(), last.sampleTime(), last.effectiveAt(), last.expiresAt(), last.invalidReason(),
          current.state(), now.toEpochMilli());
    }
    observed = new Point(progress.confirmed(), progress.initial().state().name(), current.state().name(),
        current.sampleTime(), now.toEpochMilli());
  }

  /** 子线程都退出后对照计算、入口、交付和订阅原头。在途未知保留原件，不允许当成确认。 */
  SamplingPump.Checkpoint freeze(boolean complete) {
    stages.forEach(RuntimeSamplingStage::current);
    var anchors = new LinkedHashMap<Partition, DeliveryJournal.Anchor>();
    var deliveries = new ArrayList<Settlement>();
    sinks.forEach((id, target) -> {
      var lane = lanes.get(id);
      lane.receipts().requireWriter();
      var anchor = lane.receipts().anchor();
      var status = lane.delivery().status(target);
      var progress = lane.receipts().bindings().contains(target) ? lane.receipts().progress(target) : null;
      int pending = progress == null ? 0 : progress.pending();
      int flight = progress == null ? 0 : progress.inFlight();
      long confirmed = progress == null ? 0 : progress.confirmed();
      if (!lane.journal().current().head().equals(anchor.scanned()) || anchor.unresolved() != null
          || lane.delivery().reserved() != null || status.active() != 0 || status.unknown() != flight
          || status.inFlight().items() != flight || status.confirmed() != confirmed
          || status.backlog().items() != pending + flight || complete && pending + flight != 0)
        throw new IllegalStateException("DELIVERY_SCAN_NOT_CAUGHT_UP");
      deliveries.add(new Settlement(target.targetId().value(), target.bindingVersion().value(),
          anchor.scanned(), pending, flight, confirmed));
      anchors.put(id, anchor);
    });
    var subscription = subscriber == null ? null : subscriber.receipt(point.stream()).progress();
    var proof = seal(deliveries);
    job.seal(proof);
    publish(complete ? Phase.DRAINING : Phase.STOPPING);
    return new SamplingPump.Checkpoint(probe.heads(), Map.copyOf(anchors), subscription, proof.ingress(),
        validity == null ? null : validity.freeze(complete));
  }
}
