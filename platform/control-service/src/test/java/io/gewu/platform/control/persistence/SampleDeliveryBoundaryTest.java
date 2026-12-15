package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleDelivery.*;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.plan.SampleRound;
import org.junit.jupiter.api.Test;

class SampleDeliveryBoundaryTest {
  @Test void aStoppedRunCannotDispatchAnEffectCreatedPastItsOwnCutoffByItsSuccessor() {
    var mapper=mock(RunStartMapper.class);
    var delivery=new MyBatisSampleDelivery(mapper,null);
    String digest=SampleRound.hash("{}");
    var stopped=new Row("original","tenant","org","space","owner","service","request","task","graph","1",digest,
        "run","scope",Phase.STOPPED,digest,null,null,null);
    when(mapper.gate(stopped)).thenReturn(new Gate("original","run","scope","gate","command","worker","session",
        digest,Gate.CLOSED,3));
    when(mapper.sampleTermination(stopped)).thenReturn(
        new SampleTermination.Decision("original","stop",SampleTermination.Reason.STOP,4,null,null,null,null));
    when(mapper.sampleDeliveryBinding(stopped)).thenReturn(new Binding("scope",digest,"target",digest));
    when(mapper.sampleDelivery(stopped,"effect")).thenReturn(
        new Effect("scope","effect","successor",5,1,digest,State.PENDING,null,0,null));
    when(mapper.sampleDeliveryPayload(any())).thenReturn("{}");

    var error=assertThrows(RunStartException.class,() -> delivery.authorize(stopped,"effect",Mode.STOPPED_RECONCILIATION));
    assertEquals("SAMPLE_DELIVERY_STOP_CUTOFF",error.code());
    verify(mapper,never()).reserveSampleDelivery(any(),anyString());
  }
}
