package io.gewu.platform.plan;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.plan.StrictAsyncWork.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StrictAsyncWorkTest {
  String digest = SampleRound.hash("");
  Target target = new Target("command","session","run",digest,digest,"stage","unit","branch",1);
  StartFrame frame = new StartFrame("scope","stage","unit",digest,"node",
      StrictAsyncWork.requestId("scope","stage","unit","node","cause",1),"cause",1,1,digest,
      "event",100,200,2,"lookup","params","resume",Map.of(),digest,java.util.List.of());

  @Test void onlyConfirmedFrameMayLaunchAnAttempt() {
    assertThrows(IllegalArgumentException.class, () -> new Attempt(target,frame,0,"a",1,150));
    assertThrows(IllegalArgumentException.class, () -> new Attempt(target,frame,1,"a",3,150));
    assertDoesNotThrow(() -> new Attempt(target,frame,1,"a",1,150));
  }

  @Test void existingExecutionMaterialOmitsDebugFieldsAndCannotBorrowReleasedFixture() {
    var legacy=WorkerPreparationCodec.write(frame);
    assertFalse(legacy.contains("debugFixtureDigest"));
    var attempt=new Attempt(target,frame,1,"a",1,150);
    assertFalse(WorkerPreparationCodec.write(attempt).contains("debugRead"));
    assertThrows(IllegalArgumentException.class,()->new Attempt(target,frame,1,"a",1,150,
        new DebugRead(digest,"release","fixed-area",125)));
    var outcome=new Outcome(frame.requestId(),"a","session","branch",1,"FAILED",null);
    var proof=new ResultFrame(frame.digest(),2,outcome);
    assertFalse(WorkerPreparationCodec.write(proof).contains("observedMillis"));
    var prior=WorkerPreparationCodec.read(legacy.getBytes(java.nio.charset.StandardCharsets.UTF_8),StartFrame.class);
    assertEquals(frame.digest(),prior.digest());
  }

  @Test void oldSessionAndBranchCannotComplete() {
    var stale = new Outcome(frame.requestId(),"a","previous","branch",1,"FAILED",null);
    var b = new ResultFrame(frame.digest(),2,stale);
    assertThrows(IllegalArgumentException.class, () -> new Complete(target,frame,stale,2,b.digest(),b));
    var oldBranch = new Outcome(frame.requestId(),"a","session","old",1,"FAILED",null);
    assertThrows(IllegalArgumentException.class, () -> new Complete(target,frame,oldBranch,2,b.digest(),b));
    var rebound = new Outcome(frame.requestId(),"a","session","branch",1,"FAILED",null);
    assertThrows(IllegalArgumentException.class, () -> new Complete(target,frame,rebound,1,b.digest(),b));
    assertThrows(IllegalArgumentException.class, () -> new Complete(target,frame,rebound,2,digest,b));
    assertThrows(IllegalArgumentException.class, () -> new Complete(target,frame,
        new Outcome(frame.requestId(),"a","session","branch",1,"TIMEOUT",null),2,b.digest(),b));
    assertDoesNotThrow(() -> new Complete(target,frame,rebound,2,b.digest(),b));
    assertEquals(frame, WorkerPreparationCodec.read(WorkerPreparationCodec.write(frame)
        .getBytes(java.nio.charset.StandardCharsets.UTF_8),StartFrame.class));
  }
}
