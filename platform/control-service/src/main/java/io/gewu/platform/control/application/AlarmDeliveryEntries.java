package io.gewu.platform.control.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.control.application.PartitionAuthority.Attempt;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import io.gewu.platform.json.RuntimeIdentities;
import io.gewu.platform.plan.AlarmChannel.Start;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.*;
import static io.gewu.platform.control.client.ControlJson.*;
import static io.gewu.platform.control.domain.RunTransfer.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 原分区只绑定一个定义、机组和目标。物理行号保留被排除的候选，交付序号仅用于正式责任。 */
final class AlarmDeliveryEntries {
  private static final int PAGE = 128;
  private static final String BROKEN = "ALARM_DETAIL_MISMATCH";

  record Prefix(long entries, long committed, PackageDigest digest,
                @JsonInclude(JsonInclude.Include.NON_NULL) String evidenceFormat) {
    Prefix(long entries, long committed, PackageDigest digest) {
      this(entries, committed, digest, null);
    }

    Prefix append(AlarmEntry row) {
      require(row.entryNo() == Math.incrementExact(entries), BROKEN);
      long next = committed;
      if ("COMMITTED".equals(row.entryState())) {
        next = Math.incrementExact(next);
        require(Objects.equals(row.deliverySeq(), next), BROKEN);
      }
      // 首次追加证据才切换格式。旧控制端会拒绝未知头字段，不能将未决投影成未发送。
      return new Prefix(row.entryNo(), next, hash(digest.value() + write(row)),
          row.revisionNo() >= 3 ? "alarm-lines-v1" : evidenceFormat);
    }
  }

  record Payload(Boundary frame, int calculation, int result, BusinessKey key,
                 Identity sample, Identity trigger, Result output, Identity outputId, Identity effectId) {
    String business() { return output.targets().get(0).payloadRef().value(); }
    String envelope() { return hash(output.resultKey().value()).value(); }
  }

  private static PackageDigest hash(String value) { return PackageDigest.ofBytes(value.getBytes(UTF_8)); }

  private final RunTransferMapper mapper;
  private final String partition;
  private final List<Payload> incoming = new ArrayList<>();
  private final Set<String> businesses = new HashSet<>();
  private final Set<String> envelopes = new HashSet<>();
  private final List<AlarmEntry> pending = new ArrayList<>();
  private Prefix settled;
  private Prefix current;
  private Prefix amended;
  final AlarmDeliveryEvidence.Cursor evidence;

  AlarmDeliveryEntries(RunTransferMapper mapper, Start start, AlarmDeliveryEvidence.Proof proposal) {
    this(mapper, start, proposal, null);
  }

  AlarmDeliveryEntries(RunTransferMapper mapper, Start start, AlarmDeliveryEvidence.Proof proposal,
                       AlarmDeliveryEvidence.Request query) {
    this.mapper = mapper;
    this.evidence = new AlarmDeliveryEvidence.Cursor(start, proposal, query);
    var origin = start.deliveryWriter().origin();
    partition = PartitionAuthority.key(origin.partition());
    settled = current = new Prefix(0, 0, origin.frameDigest());
  }

  /** 只消费已通过原计划、目标和 mapping 逐项核对的帧。信封和业务事件号双向唯一。 */
  void collect(RuntimeCommit frame, Boundary ref) {
    for (int i = 0; i < frame.calculations().size(); i++) {
      var calculation = frame.calculations().get(i);
      for (int j = 0; j < calculation.results().size(); j++) {
        var result = calculation.results().get(j);
        var output = RuntimeIdentities.outputId(ref.partition(), calculation.key(), result);
        var payload = new Payload(ref, i, j, calculation.key(), calculation.sampleGroupId(),
            calculation.triggerId(), result, output, RuntimeIdentities.effectId(output, result.targets().get(0)));
        require(businesses.add(payload.business()) && envelopes.add(payload.envelope()), "ALARM_EVENT_CONFLICT");
        incoming.add(payload);
      }
    }
  }

  /** 按主键顺序分批锁读，重算头所保护的前缀。只保留一个未决批，禁止用缺行后的次大序号续写。 */
  void verify(Prefix expected, Attempt last) {
    while (true) {
      var page = mapper.alarmDetails(partition, current.entries(), PAGE);
      for (var row : page) {
        var before = current;
        current = current.append(row);
        if ("CANDIDATE".equals(row.entryState())) {
          require(row.revisionNo() == 1 && last != null && last.outcome() == Outcome.UNKNOWN
              && last.candidate().frameDigest().value().equals(row.frameDigest())
              && Objects.equals(row.frameOrdinal(), pending.size()), BROKEN);
          pending.add(row);
        } else {
          require(pending.isEmpty(), BROKEN);
          if ("COMMITTED".equals(row.entryState())) {
            require(!businesses.contains(row.businessDigest()) && !envelopes.contains(row.envelopeDigest()),
                "ALARM_EVENT_CONFLICT");
            evidence.accept(row);
          } else require("EXCLUDED".equals(row.entryState()) && row.revisionNo() == 2, BROKEN);
          settled = current;
        }

        // 原前缀核验与变更后的摘要并行推进，后页的已提交行、排除行和未决候选都受头保护。
        if (amended != null) amended = amended.append(row);
        else if (evidence.change() != null) amended = before.append(evidence.change().appended());
      }
      if (page.size() < PAGE) break;
    }
    require(current.equals(expected), BROKEN);
    evidence.finish();
  }

  Prefix appendEvidence() {
    var change = evidence.change();
    require(change != null && amended != null
        && mapper.appendAlarmEvidence(partition, change.original(), change.suffix()) == 1, BROKEN);
    return amended;
  }

  Prefix register() {
    require(pending.isEmpty(), "QUERY_ORIGINAL_COMMIT");
    for (var payload : incoming) {
      var row = new AlarmEntry(Math.incrementExact(current.entries()), payload.frame().frameDigest().value(),
          pending.size(), "CANDIDATE", 1, null, null, null, write(payload));
      current = current.append(row);
      pending.add(row);
    }
    for (int i = 0; i < pending.size(); i += PAGE) {
      var batch = pending.subList(i, Math.min(i + PAGE, pending.size()));
      require(mapper.insertAlarmEntries(partition, batch) == batch.size(), BROKEN);
    }
    return current;
  }

  /** 原结论只给出引用，候选正文从锁定的明细读取。空输出帧不制造交付行。 */
  Prefix decide(Attempt decision) {
    require(decision.outcome() != Outcome.UNKNOWN, "QUERY_ORIGINAL_COMMIT");
    boolean committed = decision.outcome() == Outcome.COMMITTED;
    var frame = decision.candidate();
    for (int i = 0; i < pending.size(); i += PAGE) {
      var batch = new ArrayList<AlarmEntry>();
      for (var item : pending.subList(i, Math.min(i + PAGE, pending.size()))) {
        var payload = read(item.entryBody().getBytes(UTF_8), Payload.class);
        require(payload.frame().equals(frame), BROKEN);
        var row = new AlarmEntry(item.entryNo(), item.frameDigest(), item.frameOrdinal(),
            committed ? "COMMITTED" : "EXCLUDED", 2, committed ? Math.incrementExact(settled.committed()) : null,
            committed ? payload.business() : null, committed ? payload.envelope() : null, item.entryBody());
        settled = settled.append(row);
        batch.add(row);
      }
      require(mapper.decideAlarmEntries(partition, frame.frameDigest().value(), batch) == batch.size(), BROKEN);
    }
    return settled;
  }

  int candidates() { return pending.size(); }
}
