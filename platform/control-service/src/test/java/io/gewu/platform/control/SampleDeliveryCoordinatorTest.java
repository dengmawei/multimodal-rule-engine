package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.SampleDeliveryCoordinator;
import io.gewu.platform.control.application.SampleReceiptSink;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleDelivery.*;
import org.junit.jupiter.api.Test;

class SampleDeliveryCoordinatorTest {
  private final RunStartStore store=mock(RunStartStore.class);
  private final RunPreparationAuthority authority=mock(RunPreparationAuthority.class);
  private final SampleReceiptSink sink=mock(SampleReceiptSink.class);
  private final Actor actor=new Actor("tenant","org","space","user","control",Long.MAX_VALUE);
  private final Row run=new Row("operation","tenant","org","space","user","control","request","task","graph","1",
      SampleDelivery.hash("plan"),"run","scope",Phase.STOPPED,SampleDelivery.hash("spec"),null,null,null);
  private final Target target=new Target("receipt-target",SampleDelivery.hash("target configuration"));
  private final Binding binding=new Binding(run.runScope(),run.runSpecFingerprint(),target.targetId(),target.targetDigest());
  private final String digest=SampleDelivery.hash("{}");
  private final Effect pending=new Effect(run.runScope(),"effect",run.operationId(),1,1,digest,State.UNKNOWN,"old-attempt",1,null);
  private final Work original=new Work(binding,pending,"{}");

  @Test void lostReceiptIsQueriedOnTheSameEffectAndDoesNotCreateAnotherAttempt() {
    givenOriginal();
    var ack=new Receipt(target.targetId(),pending.effectId(),digest,"receipt");
    var confirmed=new Effect(run.runScope(),"effect",run.operationId(),1,1,digest,State.ACKNOWLEDGED,"old-attempt",1,"receipt");
    when(sink.query(original)).thenReturn(ack);
    when(store.acknowledgeSampleDelivery(actor,run,original,ack)).thenReturn(confirmed.progress());

    assertEquals(confirmed.progress(),new SampleDeliveryCoordinator(store,authority,sink)
        .advance("caller","space","request","effect",Mode.STOPPED_RECONCILIATION));
    verify(store,never()).reserveSampleDelivery(any(),any(),any(),any());
    verify(sink,never()).put(any());
  }

  @Test void anUnavailableQueryPreservesTheOriginalAttemptAndCannotTriggerAnotherWrite() {
    givenOriginal();
    when(sink.query(original)).thenThrow(new SampleReceiptSink.Unavailable());
    when(store.readSampleDelivery(actor,run,"effect")).thenReturn(pending.progress());

    assertEquals(pending.progress(),new SampleDeliveryCoordinator(store,authority,sink)
        .advance("caller","space","request","effect",Mode.STOPPED_RECONCILIATION));
    verify(store,never()).reserveSampleDelivery(any(),any(),any(),any());
    verify(sink,never()).put(any());
  }

  @Test void authoritativeAbsenceAllowsANewAttemptWithTheSameEffectIdentity() {
    givenOriginal();
    var retry=new Effect(run.runScope(),"effect",run.operationId(),1,1,digest,State.UNKNOWN,"next-attempt",2,null);
    var attempt=new Work(binding,retry,original.payload());
    var ack=new Receipt(target.targetId(),"effect",digest,"receipt");
    var confirmed=new Effect(run.runScope(),"effect",run.operationId(),1,1,digest,State.ACKNOWLEDGED,"next-attempt",2,"receipt");
    when(store.reserveSampleDelivery(actor,run,original,Mode.STOPPED_RECONCILIATION)).thenReturn(attempt);
    when(sink.put(attempt)).thenReturn(ack);
    when(store.acknowledgeSampleDelivery(actor,run,attempt,ack)).thenReturn(confirmed.progress());

    assertEquals(confirmed.progress(),new SampleDeliveryCoordinator(store,authority,sink)
        .advance("caller","space","request","effect",Mode.STOPPED_RECONCILIATION));
    var order=inOrder(sink,store);
    order.verify(sink).query(original);
    order.verify(store).reserveSampleDelivery(actor,run,original,Mode.STOPPED_RECONCILIATION);
    order.verify(sink).put(attempt);
  }

  private void givenOriginal() {
    when(authority.authorize("caller","space")).thenReturn(actor);
    when(store.find(actor,"request")).thenReturn(run);
    when(store.authorizeSampleDelivery(actor,run,"effect",Mode.STOPPED_RECONCILIATION)).thenReturn(original);
    when(sink.target()).thenReturn(target);
  }
}
