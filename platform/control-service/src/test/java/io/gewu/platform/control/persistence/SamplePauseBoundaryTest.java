package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SamplePause;
import org.junit.jupiter.api.Test;

class SamplePauseBoundaryTest {
  @Test void bufferedInputRemainsAdmittedButCannotBeWorkedThroughThePauseCut() {
    var decision=new SamplePause.Decision("operation","pause",2,4,3,2,null,SamplePause.Phase.PAUSING);
    assertDoesNotThrow(() -> decision.requireIssued(3));
    var blocked=assertThrows(RunStartException.class,() -> decision.requireIssued(4));
    assertEquals("SAMPLE_PAUSE_CUTOFF",blocked.code());
    assertEquals(4,decision.acceptedPosition());
  }
}
