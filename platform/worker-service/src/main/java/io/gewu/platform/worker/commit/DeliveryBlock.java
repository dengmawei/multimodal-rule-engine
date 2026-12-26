package io.gewu.platform.worker.commit;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.worker.commit.DeliveryLedger.Action;
import io.gewu.platform.worker.commit.DeliveryLedger.Event;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
import io.gewu.platform.worker.delivery.HttpTarget;
import java.util.List;
import java.util.Objects;

/** 同轮共享许可、计算头与目标绑定。数组与原 v1 对象区分，字段顺序属于存储协议。 */
@JsonFormat(shape = JsonFormat.Shape.ARRAY)
record DeliveryBlock(String format, Permit writer, Boundary head, HttpTarget.Binding binding, List<Row> rows) {
  private static final String FORMAT = "worker-delivery-block-v1";

  record Row(Identity effectId, PackageDigest payloadDigest, long attemptNo, Action action, Identity receiptId) {
    Row { Objects.requireNonNull(action); }
  }

  DeliveryBlock {
    rows = List.copyOf(rows);
    // 连续两轮可同时包含前轮确认和后轮预留，每轮独立受 HTTP 笔数上限约束。
    if (!FORMAT.equals(format) || rows.size() < 2 || rows.size() > 2 * HttpTarget.MAX_BATCH)
      throw new IllegalArgumentException("JOURNAL_BLOCK_INVALID");
  }

  static DeliveryBlock pack(List<Entry> entries) {
    var first = entries.get(0);
    var binding = first.delivery().binding();
    var rows = entries.stream().map(entry -> {
      var event = entry.delivery();
      if (!first.writer().equals(entry.writer()) || !first.head().equals(entry.head())
          || event == null || !binding.equals(event.binding()))
        throw new IllegalArgumentException("JOURNAL_BLOCK_MISMATCH");

      var attempt = event.attempt();
      return new Row(attempt.effectId(), attempt.payloadDigest(), attempt.attemptNo(),
          event.action(), event.receiptId());
    }).toList();
    return new DeliveryBlock(FORMAT, first.writer(), first.head(), binding, rows);
  }

  /** 全部还原成原有事件后再交给分区逐笔校验，不能以整块成功代替某个效果的回执。 */
  List<Entry> expand() {
    return rows.stream().map(row -> {
      var attempt = new Attempt(binding.target(), row.effectId(), row.payloadDigest(), row.attemptNo());
      var event = new Event(binding, attempt, row.action(), row.receiptId());
      return new Entry(Entry.FORMAT, writer, head, null, event);
    }).toList();
  }
}
