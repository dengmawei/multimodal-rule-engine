package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.AlarmDeliveryEntries.Payload;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.AlarmChannel.Start;
import java.util.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 控制库只保管独立核验过的交付日志事实。内部请求只有原笔身份，不接受回执或发送许可。 */
final class AlarmDeliveryEvidence {
  static final String INVALID = "ALARM_DELIVERY_UNPROVEN";

  enum Kind { RESERVE, CONFIRM }
  enum State { NOT_SENT, UNKNOWN, CONFIRMED }
  record Request(long sequence, Boundary frame, Identity attemptId) {
    Request {
      List.of(frame, attemptId);
      require(sequence > 0 && frame.commitSeq() > 0, INVALID);
    }
  }
  record Journal(String cluster, String topic, String topicId, int partition) {
    static Journal of(Start start) {
      var storage = start.storage();
      return new Journal(storage.clusterId(), storage.journalTopic(), storage.journalId(),
          start.deliveryWriter().index() * 2 + 1);
    }
  }
  record Anchor(long sequence, PackageDigest digest, Boundary scanned, Boundary unresolved, Boundary releaseThrough) {
    Anchor {
      List.of(digest, scanned, releaseThrough);
      require(sequence > 0 && unresolved == null && scanned.partition().equals(releaseThrough.partition())
          && atOrBefore(releaseThrough, scanned), INVALID);
    }

    static boolean atOrBefore(Boundary a, Boundary b) {
      return a.commitSeq() < b.commitSeq() || a.equals(b);
    }
  }

  /** previous 是同一日志上一笔已保管的交付动作锚点，期间允许有扫描。只接受无未决扫描的前缀。 */
  record Proof(Kind kind, PackageDigest startDigest, long epoch, Journal journal, Request request,
               Identity envelope, RuntimeDelivery delivery, Anchor previous, Anchor anchor) {
    Proof {
      List.of(kind, startDigest, journal, request, envelope, delivery, anchor);
      require((kind == Kind.CONFIRM) == (delivery.confirmation() != null), INVALID);
    }
  }

  /** 只查预先独立核实的本地快照，须证明原日志已提交、前缀连续且无未决扫描。禁止在控制事务访问外部。 */
  interface Source {
    Proof committed(Start start, Request request, Kind kind);
    Source UNAVAILABLE = (start, request, kind) -> null;
  }

  record Item(Request request, Identity envelope, Target target, Identity effect, State state,
              Anchor anchor, RuntimeDelivery.Confirmation receipt) {}
  record Change(AlarmEntry original, String suffix) {
    AlarmEntry appended() {
      var row = original;
      return new AlarmEntry(row.entryNo(), row.frameDigest(), row.frameOrdinal(), row.entryState(),
          Math.incrementExact(row.revisionNo()), row.deliverySeq(), row.businessDigest(), row.envelopeDigest(),
          row.entryBody() + suffix);
    }
  }

  /** 旧正文为单行紧凑 JSON。只以真实 LF 分段，转义换行属于正文，末尾空段也必须拒绝。 */
  record Lines(Payload payload, Proof reserve, Proof confirm) {
    static Lines decode(AlarmEntry row) {
      var segments = row.entryBody().split("\n", -1);
      require(segments.length <= 3 && row.revisionNo() == segments.length + 1
          && !row.entryBody().contains("\r"), INVALID);
      var payload = decodeLine(segments[0], Payload.class);
      var reserve = segments.length > 1 ? decodeLine(segments[1], Proof.class) : null;
      var confirm = segments.length > 2 ? decodeLine(segments[2], Proof.class) : null;
      require((reserve == null || reserve.kind() == Kind.RESERVE)
          && (confirm == null || confirm.kind() == Kind.CONFIRM), INVALID);
      return new Lines(payload, reserve, confirm);
    }

    private static <T> T decodeLine(String text, Class<T> type) {
      require(!text.isBlank(), INVALID);
      var value = read(text.getBytes(UTF_8), type);
      require(value != null && write(value).equals(text), INVALID);
      return value;
    }
  }

  /** 每次锁读从头复核，最多保留首个未结、最后确认及本次请求，不能用最大回执跨过空洞。 */
  static final class Cursor {
    private final Start start;
    private final PackageDigest digest;
    private final Proof proposed;
    private final Request query;
    private Item selectedItem;
    private Proof latestReserve;
    private Anchor previous;
    private Item firstOpen;
    private Item lastConfirmed;
    private State result;
    private Change change;
    private long confirmed;

    Cursor(Start start, Proof proposed, Request query) {
      this.start = start;
      this.digest = start.digest();
      this.proposed = proposed;
      this.query = query;
    }

    private RuntimeDelivery original(AlarmEntry row, Payload payload) {
      var frame = payload.frame();
      var output = payload.output();
      require(start.deliveryWriter().origin().partition().equals(frame.partition())
          && frame.frameDigest().value().equals(row.frameDigest()) && output.targets().size() == 1
          && frame.partition().stageId().equals(output.nodeId()) && "out".equals(output.portId().value())
          && "1".equals(output.revision().value()) && "groups".equals(payload.key().domain().value())
          && payload.business().equals(row.businessDigest()) && payload.envelope().equals(row.envelopeDigest())
          && payload.key().value().equals(start.delivery().groupId()), INVALID);
      var target = output.targets().get(0);
      var id = RuntimeIdentities.outputId(frame.partition(), payload.key(), output);
      var effect = RuntimeIdentities.effectId(id, target);
      require(target.targetId().equals(start.delivery().target().targetId())
          && target.bindingVersion().equals(start.delivery().target().bindingRevision())
          && id.equals(payload.outputId()) && effect.equals(payload.effectId()), INVALID);
      return new RuntimeDelivery(2, frame, id, target, effect, 1, RuntimeIdentities.attemptId(effect, 1), null);
    }

    private void verify(Proof proof, Kind kind, Request request, Identity envelope, RuntimeDelivery original) {
      var anchor = proof.anchor();
      require(proof.kind() == kind && digest.equals(proof.startDigest())
          && proof.epoch() == start.deliveryWriter().deliveryEpoch() && Journal.of(start).equals(proof.journal())
          && request.equals(proof.request()) && envelope.equals(proof.envelope())
          && original.reconcile(proof.delivery()).equals(proof.delivery())
          && request.frame().partition().equals(anchor.scanned().partition())
          && Anchor.atOrBefore(request.frame(), anchor.scanned())
          && Objects.equals(previous, proof.previous()), INVALID);
      if (previous != null)
        require(previous.sequence() < anchor.sequence() && !previous.digest().equals(anchor.digest())
            && Anchor.atOrBefore(previous.scanned(), anchor.scanned())
            && Anchor.atOrBefore(previous.releaseThrough(), anchor.releaseThrough()), INVALID);
      if (kind == Kind.RESERVE)
        require(anchor.releaseThrough().commitSeq() == request.frame().commitSeq() - 1, INVALID);
      previous = anchor;
    }

    /** 若下一责任已在当时扫描范围内，只能释放到其前驱；否则当时应已释放至扫描头。 */
    private void checkRelease(Boundary next) {
      if (lastConfirmed == null) return;
      var anchor = lastConfirmed.anchor();
      if (next == null || next.commitSeq() > anchor.scanned().commitSeq())
        require(anchor.releaseThrough().equals(anchor.scanned()), INVALID);
      else require(anchor.releaseThrough().commitSeq() == next.commitSeq() - 1, INVALID);
    }

    void accept(AlarmEntry row) {
      var lines = Lines.decode(row);
      var payload = lines.payload();
      var attempt = original(row, payload);
      var request = new Request(row.deliverySeq(), payload.frame(), attempt.attemptId());
      var envelope = payload.output().resultKey();
      var reserve = lines.reserve();
      var confirm = lines.confirm();
      if (firstOpen == null) checkRelease(request.frame());

      boolean selected = proposed != null && proposed.request().sequence() == row.deliverySeq();
      if (selected) {
        require(request.equals(proposed.request()), INVALID);
        var existing = proposed.kind() == Kind.RESERVE ? reserve : confirm;
        if (existing != null) {
          require(existing.equals(proposed), INVALID);
        } else {
          require(firstOpen == null, "ALARM_EARLIER_DELIVERY_OPEN");
          if (proposed.kind() == Kind.RESERVE) reserve = proposed;
          else {
            require(reserve != null, INVALID);
            confirm = proposed;
          }
          change = new Change(row, "\n" + write(proposed));
        }
      }

      if (reserve != null) {
        require(firstOpen == null, INVALID);
        verify(reserve, Kind.RESERVE, request, envelope, attempt);
        latestReserve = reserve;
      }
      if (confirm != null) {
        verify(confirm, Kind.CONFIRM, request, envelope, attempt);
        confirmed++;
        lastConfirmed = new Item(request, envelope, attempt.target(), attempt.effectId(),
            State.CONFIRMED, confirm.anchor(), confirm.delivery().confirmation());
      }
      // 精确原号可以早于最后确认或晚于首个未结，绝不借另一行的状态填补缺项。
      boolean requested = query != null && query.sequence() == request.sequence();
      if (requested) require(request.equals(query), INVALID);
      if (confirm == null && (firstOpen == null || requested)) {
        var item = new Item(request, envelope, attempt.target(), attempt.effectId(),
            reserve == null ? State.NOT_SENT : State.UNKNOWN, reserve == null ? null : reserve.anchor(), null);
        if (firstOpen == null) firstOpen = item;
        if (requested) selectedItem = item;
      }
      if (requested && confirm != null) selectedItem = lastConfirmed;
      if (selected) result = confirm != null ? State.CONFIRMED : State.UNKNOWN;
    }

    void finish() {
      if (firstOpen == null) checkRelease(null);
      require(proposed == null || result != null, INVALID);
    }

    Change change() { return change; }
    State result() { return result; }
    Item selectedItem() { return selectedItem; }
    Proof latestReserve() { return latestReserve; }
    Item firstOpen() { return firstOpen; }
    Item lastConfirmed() { return lastConfirmed; }
    long confirmed() { return confirmed; }
    long unknown() { return firstOpen != null && firstOpen.state() == State.UNKNOWN ? 1 : 0; }
  }
}
