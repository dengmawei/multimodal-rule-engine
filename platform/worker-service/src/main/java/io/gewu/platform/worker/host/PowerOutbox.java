package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.*;
import java.time.Duration;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 固定功率会话独占积分交付分区。每个输出随计算帧登记原文，独立回执落定后才核销效果。 */
final class PowerOutbox implements AutoCloseable, DeliveryJournal.Access, TargetDelivery.Access {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private final PowerChannel.Start start;
  private final SamplingChannel.Writer writer;
  private final RuntimeAccess.Control control;
  private final RuntimeArchive archive;
  private final Runnable guard;
  private final Map<String, Object> kafka;
  private final KafkaBatchLog.Binding log;
  private final DeliveryJournal.Binding binding;
  private final DeliveryEndpoint.Http endpoint;
  private final DeliveryJournal receipts;
  private final TargetDelivery delivery;

  PowerOutbox(PowerChannel.Start start, SamplingPump.Local local, KafkaBatchLog.Binding log,
              RuntimeAccess.Control control, RuntimeArchive archive, Runnable guard) {
    this.start = start;
    this.control = control;
    this.archive = archive;
    this.guard = guard;
    this.log = log;
    kafka = local.kafka();
    writer = start.writers().get(1);
    var spec = start.delivery().target();
    binding = new DeliveryJournal.Binding(writer.origin().partition(), PowerPlan.INTEGRAL, new Identity("out"),
        spec.targetId(), spec.bindingRevision());

    var name = spec.targetId().value();
    var version = spec.bindingRevision().value();
    var prefix = name + "/" + version + "/";
    var entries = Arrays.stream(local.targets().split(",")).filter(row -> row.startsWith(prefix)).toList();
    if (entries.size() != 1) throw new SecurityException("TARGET_BINDING_DENIED");
    var client = new HttpTarget(new ResultDelivery.Target(spec.targetId(), spec.bindingRevision()),
        entries.get(0).substring(prefix.length()), local.credential().apply(name + "." + version),
        Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1);
    if (!start.delivery().endpointDigest().equals(client.binding().endpoint()))
      throw new SecurityException("TARGET_BINDING_DENIED");
    endpoint = new DeliveryEndpoint.Http(client);

    receipts = DeliveryJournal.open(kafka, log, writer.origin(), writer.deliveryEpoch(), this);
    try {
      var limit = new TargetDelivery.Limits(128, 1048576);
      delivery = new TargetDelivery(receipts, this, limit,
          Map.of(binding, new TargetDelivery.Route(endpoint, limit, limit)));
    } catch (RuntimeException | Error failure) {
      receipts.close();
      throw failure;
    }
  }

  @Override public void requireWriter(long epoch) {
    guard.run();
    if (writer.deliveryEpoch() != epoch) throw new SecurityException("DELIVERY_LEASE_DENIED");
    control.power(start);
    control.checkDelivery(start.receipt(), writer.authority(), epoch, start.digest());
  }

  @Override public Lookup lookup(Boundary ref) {
    var original = control.original(start.receipt(), writer.authority(), ref).orElseThrow();
    if (!original.candidate().equals(ref) || !ref.partition().equals(binding.partition()))
      throw new SecurityException("ATTEMPT_MISMATCH");
    return new Lookup(2, ref, original.outcome());
  }

  @Override public RuntimeCommit committed(Boundary ref) {
    var frame = CODEC.read(new String(archive.read(ref.frameDigest()), UTF_8), RuntimeCommit.class);
    if (!CODEC.reference(frame).equals(ref)) throw new IllegalStateException("ATTEMPT_MISMATCH");
    start.requireTargets(frame);
    return frame;
  }

  @Override public byte[] read(Target target) { return archive.read(target.payloadDigest()); }
  @Override public int size(Target target) { return read(target).length; }

  @Override public void requireDelivery(DeliveryJournal.Binding actual, DeliveryEndpoint receiver,
                                        TargetDelivery.Operation operation) {
    if (!binding.equals(actual) || endpoint != receiver) throw new SecurityException("TARGET_BINDING_DENIED");
    guard.run();
  }

  @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
    requireWriter(writer.deliveryEpoch());
    start.requireTargets(frame);
  }

  List<Target> targets(Identity event, byte[] bytes) {
    var target = start.delivery().payload(event, bytes);
    archive.retain(target.payloadDigest(), bytes);
    return List.of(target);
  }

  void reserve(RuntimeCommit frame, Authority owner) { delivery.reserve(frame, owner); }

  void verify(RuntimeCommit frame, List<String> outputs) {
    start.requireTargets(frame);
    var results = frame.calculations().stream().flatMap(c -> c.results().stream()).toList();
    if (results.size() != outputs.size()) throw new IllegalStateException("POWER_OUTPUT_CONFLICT");
    for (int i = 0; i < results.size(); i++) {
      var target = results.get(i).targets().get(0);
      var bytes = outputs.get(i).getBytes(UTF_8);
      if (!Arrays.equals(bytes, read(target))) throw new IllegalStateException("DELIVERY_CONTENT_CONFLICT");
    }
  }

  /** 只扫描已由计算日志回读的前缀。提交响应丢失时保留原额度，禁止提前登记下一批。 */
  void catchUp(RuntimeJournal journal) {
    var head = journal.current().head();
    for (long i = receipts.scanned().commitSeq() + 1; i <= head.commitSeq(); i++)
      if (delivery.scan(journal.reference(i)) != Decision.RESTORE_COMMITTED)
        throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    if (delivery.reserved() != null) {
      var pending = delivery.reserved().original();
      if (lookup(pending).outcome() != Outcome.NOT_COMMITTED
          || delivery.scan(pending) != Decision.RECHECK_FOR_RETRY)
        throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    }
    if (!receipts.scanned().equals(head)) throw new IllegalStateException("DELIVERY_SCAN_NOT_CAUGHT_UP");
  }

  /** 只有显式推进才接触目标。未决时本轮只查原尝试，下一轮才允许领取新的效果。 */
  void publish() {
    if (delivery.status(binding).unknown() > 0) {
      delivery.poll(binding, TargetDelivery.Operation.LOOKUP);
      return;
    }
    while (delivery.status(binding).unknown() == 0
        && delivery.poll(binding, TargetDelivery.Operation.SEND).isPresent()) {
      // 每个请求均由 TargetDelivery 再次核验当前租约，丢回执后立即停领。
    }
  }

  List<PowerChannel.Settlement> evidence(Boundary head, int count) {
    requireWriter(writer.deliveryEpoch());
    var anchor = receipts.anchor();
    if (!head.equals(anchor.scanned()) || anchor.unresolved() != null)
      throw new IllegalStateException("DELIVERY_SCAN_NOT_CAUGHT_UP");
    PowerLog.verifyDelivery(kafka, log, writer.origin(), anchor);
    if (count == 0 && receipts.bindings().isEmpty()) return List.of();
    if (!receipts.bindings().equals(Set.of(binding))) throw new IllegalStateException("TARGET_BINDING_DENIED");
    var items = receipts.items(binding, 0, count + 1);
    if (items.size() != count) throw new IllegalStateException("DELIVERY_COUNT_MISMATCH");
    var result = new ArrayList<PowerChannel.Settlement>();
    for (var item : items) {
      var ref = item.responsibility().position().committed();
      var frame = committed(ref);
      var attempts = item.attempts();
      if (attempts.size() > 1) throw new IllegalStateException("ATTEMPT_MISMATCH");
      var attempt = attempts.isEmpty() ? null : attempts.get(0).delivery();
      if (attempt != null) CODEC.requireDelivery(frame, lookup(ref), attempt);
      result.add(new PowerChannel.Settlement(CODEC.write(frame), attempt == null ? null : CODEC.write(attempt)));
    }
    return List.copyOf(result);
  }

  @Override public void close() { receipts.close(); }
}
