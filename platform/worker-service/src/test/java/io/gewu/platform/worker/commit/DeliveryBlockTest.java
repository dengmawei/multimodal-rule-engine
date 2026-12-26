package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.DeliveryLedger.Action;
import io.gewu.platform.worker.commit.DeliveryLedger.Event;
import io.gewu.platform.worker.commit.PartitionJournal.Entry;
import io.gewu.platform.worker.delivery.HttpTarget.Binding;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeliveryBlockTest {
  private Entry event(Binding binding, int position, Action action) {
    var delivery = HttpDeliveryTest.step(position, "G" + position).deliveries().get(0).delivery();
    var attempt = new Attempt(binding.target(), delivery.effectId(), delivery.payloadDigest(), 1);
    var event = new Event(binding, attempt, action, action == Action.APPLIED ? id("receipt") : null);
    return new Entry(Entry.FORMAT, permit(1), START, null, event);
  }

  @Test void onlyMatchingHeadsAndBindingsCanShareARecord() throws Exception {
    try (var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B")) {
      var first = event(a.batchClient().binding(), 20, Action.APPLIED);
      var second = event(first.delivery().binding(), 21, Action.CONFLICT);
      var events = List.of(first, second);
      var block = DeliveryBlock.pack(events);
      var wire = WorkerPreparationCodec.write(block);
      assertTrue(wire.startsWith("[\"worker-delivery-block-v1\","));
      assertEquals(events, KafkaBatchLog.canonical(wire.getBytes(UTF_8), DeliveryBlock.class).expand());
      assertThrows(IllegalStateException.class,
          () -> KafkaBatchLog.canonical((wire + " ").getBytes(UTF_8), DeliveryBlock.class));
      assertThrows(IllegalArgumentException.class, () -> DeliveryBlock.pack(List.of(first)));
      var other = event(b.batchClient().binding(), 21, Action.CONFLICT);
      assertThrows(IllegalArgumentException.class, () -> DeliveryBlock.pack(List.of(first, other)));
      var changed = new Entry(Entry.FORMAT, permit(2), START, null, second.delivery());
      assertThrows(IllegalArgumentException.class, () -> DeliveryBlock.pack(List.of(first, changed)));
      var next = batch(1, START, "ahead", input(20, "10", null)).reference().result();
      var advanced = new Entry(Entry.FORMAT, permit(1), next, null, second.delivery());
      assertThrows(IllegalArgumentException.class, () -> DeliveryBlock.pack(List.of(first, advanced)));
    }
  }
}
