package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleIngress.Lane;
import io.gewu.platform.control.domain.SampleIngress.Inbox;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.contracts.PackageDigest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class SampleIngressTest {
  private final Lane lane = Lane.initial("operation","scope","source","edge","exchange","sink","in");
  private final Inbox inbox = new Inbox("operation","sink",1,6);
  private final SampleInput.StoredRecord input = new SampleInput.StoredRecord(1,"c1",
      PackageDigest.ofBytes("original".getBytes(StandardCharsets.UTF_8)).value(),"original");

  @Test void retainsDeliveryIdentityAcrossRetriesAndSeparatesLaneFromInboxSequence() {
    var accepted = SampleIngress.delivery(lane,inbox,input,1);
    assertEquals(accepted,SampleIngress.delivery(lane,inbox,input,1));
    assertEquals("c1",accepted.eventId());
    assertEquals(1,accepted.edgeSequence());
    assertEquals(7,accepted.unitSequence());
    assertEquals(1,accepted.inboxEpoch());
    assertNotEquals(accepted.deliveryId(),SampleIngress.delivery(
        Lane.initial("operation","scope","source","other-edge","other-exchange","sink","in"),inbox,input,1).deliveryId());
  }

  @Test void rejectsGapsAndWrongInboxBeforeAllocatingASequence() {
    assertEquals("SAMPLE_INGRESS_GAP",assertThrows(RunStartException.class,
        () -> SampleIngress.requireNext(0,2)).code());
    assertThrows(IllegalArgumentException.class,() ->
        SampleIngress.delivery(lane,new Inbox("operation","another-unit",1,6),input,1));
  }
}
