package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.delivery.*;
import java.time.Duration;
import java.util.*;

/** 持续告警原分区独占一条交付日志。只有原计算提交、交付扫描和独立持有均确认后才可发送。 */
final class AlarmOutbox implements AutoCloseable, TargetDelivery.GuardedSend {
  private final RuntimeJournal source;
  private final RuntimeArchive archive;
  private final ResolvedNode node;
  private final AlarmFence fence;
  private final DeliveryEndpoint.Http endpoint;
  private final TargetDelivery queue;
  final AlarmEventIndex events;
  final DeliveryJournal.Binding binding;
  final DeliveryJournal receipts;
  private final AlarmDeliverySession session;
  private boolean ready;

  static AlarmOutbox bind(AlarmChannel.Start start, PackageDigest graph, ResolvedNode node, SamplingPump.Local local,
                          KafkaBatchLog.Binding log, RuntimeArchive archive, RuntimeJournal journal,
                          RuntimeAccess access, RuntimeAccess.Control control) {
    var writer = start.deliveryWriter();
    var storage = start.storage();
    if (writer.index() != 2 || !log.clusterId().equals(storage.clusterId())
        || !log.topicId().toString().equals(storage.journalId()) || !log.log().topic().equals(storage.journalTopic())
        || log.log().partition() != writer.index() * 2 + 1) throw new SecurityException("ALARM_SCOPE_MISMATCH");
    var grant = start.delivery();
    var target = grant.target();
    journal.requireSession(start.receipt(), control, writer.origin(), archive);
    control.alarm(start);
    var prefix = target.targetId().value() + "/" + target.bindingRevision().value() + "/";
    var rows = Arrays.stream(local.targets().split(",")).filter(row -> row.startsWith(prefix)).toList();
    if (rows.size() != 1) throw new SecurityException("TARGET_BINDING_DENIED");
    var client = new HttpTarget(new ResultDelivery.Target(target.targetId(), target.bindingRevision()),
        rows.get(0).substring(prefix.length()),
        local.credential().apply(target.targetId().value() + "." + target.bindingRevision().value()),
        Duration.ofSeconds(5), HttpTarget.Capability.LOOKUP, 1);
    var scope = new AlarmFence.Scope(writer.origin(), graph, grant.groupId(), target, grant.endpointDigest());
    var session = new AlarmDeliverySession(start, journal, control, scope);
    return new AlarmOutbox(scope, node, local.kafka(), log, archive, journal, access.delivery(journal, start.digest()),
        writer.deliveryEpoch(), session, client);
  }

  AlarmOutbox(AlarmFence.Scope scope, ResolvedNode node, Map<String, Object> settings, KafkaBatchLog.Binding log,
              RuntimeArchive archive, RuntimeJournal source, DeliveryJournal.Access authority, long epoch,
              AlarmFence.Holder holder, HttpTarget client) {
    this.source = source;
    this.archive = archive;
    this.node = node;
    var target = scope.target();
    if (!scope.endpoint().equals(client.binding().endpoint()) || client.batched()
        || client.binding().capability() != HttpTarget.Capability.LOOKUP || client.binding().maxAttempts() != 1
        || !client.binding().target().equals(new ResultDelivery.Target(target.targetId(), target.bindingRevision())))
      throw new SecurityException("TARGET_BINDING_DENIED");
    var part = scope.origin().partition();
    events = new AlarmEventIndex(part, scope.group(), node, target, archive);
    binding = new DeliveryJournal.Binding(part, part.stageId(), new Identity("out"), target.targetId(),
        target.bindingRevision());
    endpoint = new DeliveryEndpoint.Http(client);
    session = holder instanceof AlarmDeliverySession bound ? bound : null;
    authority.requireWriter(epoch);
    fence = new AlarmFence(scope, epoch, holder, source.current().head());
    receipts = DeliveryJournal.open(settings, log, scope.origin(), epoch, authority, fence.required());
    try {
      if (session != null) {
        if (receipts.anchor().sequence() != 1 || !scope.origin().equals(receipts.scanned()))
          throw new SecurityException("ALARM_SEAL_MISMATCH");
        session.attach(receipts, binding);
      }
      fence.requireCurrent(source, receipts);
      var limits = new TargetDelivery.Limits(128, 1048576);
      queue = new TargetDelivery(receipts, this, limits,
          Map.of(binding, new TargetDelivery.Route(endpoint, limits, limits)));
    } catch (RuntimeException | Error failure) {
      receipts.close();
      throw failure;
    }
  }

  void requireSource(RuntimeJournal journal, RuntimeArchive storage, PackageDigest graph,
                     ResolvedNode operator, Identity group, Identity next) {
    if (journal != source || storage != archive || !node.equals(operator)
        || !fence.scope.graph().equals(graph) || !fence.scope.group().equals(group)
        || !new Identity("mapping").equals(next)) throw new SecurityException("ALARM_DELIVERY_DENIED");
  }

  @Override public byte[] read(Target target) {
    events.read(target);
    return archive.read(target.payloadDigest());
  }

  @Override public int size(Target target) { return read(target).length; }

  @Override public void requireStorage(RuntimeCommit frame, TargetDelivery.Usage additions) {
    receipts.requireWriter();
    if (!ready || !source.current().head().equals(frame.predecessor()) || additions.items() != frame.handoffs().size())
      throw new IllegalStateException("ALARM_PREFIX_MISMATCH");
  }

  @Override public void requireDelivery(DeliveryJournal.Binding actual, DeliveryEndpoint remote,
                                        TargetDelivery.Operation operation) {
    if (!binding.equals(actual) || remote != endpoint) throw new SecurityException("TARGET_BINDING_DENIED");
    requireReady();
    if (operation == TargetDelivery.Operation.LOOKUP) fence.requireLookup(source, receipts, binding);
  }

  @Override public void beforeSend(DeliveryJournal.Binding actual, RuntimeDelivery attempt,
                                   DeliveryJournal.Anchor anchor) {
    if (!binding.equals(actual)) throw new SecurityException("TARGET_BINDING_DENIED");
    fence.beforeSend(source, receipts, attempt, anchor);
  }

  void append(RuntimeCommit frame, Authority owner, byte[] state) {
    // 只登记计算责任，不领取目标。提交或查证中断后一律停在原笔，重开核实前缀后才能推进。
    var original = queue.reserve(frame, owner).original();
    ready = false;
    if (!source.append(frame, state, this::read).head().equals(original))
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    catchUp();
  }

  /** 先由分区重放核实全部计算原件。只补扫查实提交的原批，未知和日志缺口绝不释放。 */
  void catchUp() {
    var head = source.current().head();
    for (long sequence = receipts.scanned().commitSeq() + 1; sequence <= head.commitSeq(); sequence++)
      if (queue.scan(source.reference(sequence)) != Decision.RESTORE_COMMITTED)
        throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    if (!head.equals(receipts.scanned()) || receipts.unresolved() != null || queue.reserved() != null)
      throw new IllegalStateException("DELIVERY_SCAN_NOT_CAUGHT_UP");
    ready = true;
  }

  private void requireReady() {
    if (!ready || !source.current().head().equals(receipts.scanned()))
      throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
    receipts.requireWriter();
    fence.requireCurrent(source, receipts);
  }

  /** 独立交付步骤一次只推进一个效果。原尝试未决时本轮仅查证，不同时领取恢复事件。 */
  synchronized Optional<TargetDelivery.Result> publish() {
    if (session != null && session.reconcileOnly()) return Optional.empty();
    requireReady();
    return poll(queue.status(binding).unknown() == 0 ? TargetDelivery.Operation.SEND : TargetDelivery.Operation.LOOKUP);
  }

  private Optional<TargetDelivery.Result> poll(TargetDelivery.Operation operation) {
    var result = queue.poll(binding, operation);
    if (session != null && result.isPresent()
        && result.get().evidence().finding() == DeliveryEndpoint.Finding.CONFIRMED)
      session.confirmed(result.get().attempt());
    return result;
  }

  /** 仅消费本计算头下的已知积压。一次查证不能顺带领取下一笔，响应未知时立即停领。 */
  synchronized void publishCommitted(Boundary head) {
    if (session == null || !head.equals(receipts.scanned())) throw new SecurityException("ALARM_SCOPE_MISMATCH");
    requireReady();
    var status = queue.status(binding);
    int limit = status.unknown() == 0 ? status.backlog().items() : 1;
    for (int i = 0; i < limit; i++) {
      Optional<TargetDelivery.Result> result;
      try {
        result = publish();
        if (result.isPresent() && status.unknown() == 0
            && result.get().evidence().finding() == DeliveryEndpoint.Finding.UNKNOWN) {
          // 本轮只对已获准且实际尝试过的原笔查一次回执，到此停领。
          result = poll(TargetDelivery.Operation.LOOKUP);
          if (result.isPresent() && result.get().evidence().finding() == DeliveryEndpoint.Finding.CONFIRMED) break;
        }
      } catch (RuntimeException failure) {
        // 控制回调丢应答只读原号，绝不重发。查证异常不能掩盖首次失败。
        try {
          session.reconcileOnly();
        } catch (RuntimeException unavailable) {
          failure.addSuppressed(unavailable);
        }
        throw failure;
      }
      if (result.isEmpty() || result.get().evidence().finding() != DeliveryEndpoint.Finding.CONFIRMED)
        throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    }
    requireReady();
    var settled = queue.status(binding);
    if (settled.backlog().items() != 0 || settled.unknown() != 0 || !head.equals(receipts.releaseThrough()))
      throw new IllegalStateException("QUERY_ORIGINAL_ATTEMPT");
    session.requireComplete(head, settled.confirmed());
  }

  @Override public void close() { receipts.close(); }
}
