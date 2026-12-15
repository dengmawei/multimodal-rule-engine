package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.control.domain.RunStartException;
import org.junit.jupiter.api.Test;

class SampleTerminationTest {
  @Test void endRequiresTheWholeSourceAndStopUsesOnlyAcceptedInput() {
    assertEquals(1,SampleTermination.cutoff(SampleTermination.Reason.STOP,2,1));
    assertEquals(0,SampleTermination.cutoff(SampleTermination.Reason.STOP,2,0));
    assertEquals(2,SampleTermination.cutoff(SampleTermination.Reason.END,2,2));
    assertEquals("SAMPLE_END_BEFORE_INPUT_ACCEPTED",assertThrows(RunStartException.class,
        () -> SampleTermination.cutoff(SampleTermination.Reason.END,2,1)).code());
  }

  @Test void fullVerdictNeedsCompletedInputAndUntruncatedCapture() {
    assertTrue(SampleTermination.completeEvidence(2,2,2,2,true));
    assertFalse(SampleTermination.completeEvidence(2,2,2,1,true));
    assertFalse(SampleTermination.completeEvidence(2,1,1,1,true));
    assertFalse(SampleTermination.completeEvidence(2,2,2,2,false));
  }
}
