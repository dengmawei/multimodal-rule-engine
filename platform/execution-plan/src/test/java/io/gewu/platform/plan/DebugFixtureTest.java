package io.gewu.platform.plan;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.DebugFixture.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class DebugFixtureTest {
  private static final String RECORD = new EventRecordJsonCodec().encode(new EventRecord(new Identity("same"),
      new OutputRecord("measurement",new TextValue("D42"),new TimestampValue(2,0),new ObjectValue(Map.of()),
          new Quality(Set.of("GOOD"),null,List.of()),new RecordChange.Append()), Map.of()));

  private static Step source(String id, Kind kind, Long time) {
    return new Step(id,kind,"p",kind==Kind.DATA?RECORD:null,time,null,null);
  }
  private static DebugFixture fixture(Step... steps) {
    return new DebugFixture(List.of("p","other"),0,10000,0L,List.of(steps),List.of(),7);
  }

  @Test void preservesDuplicateBusinessIdentityAndDoesNotInventProgress() {
    var sample = fixture(source("1",Kind.DATA,null),source("2",Kind.DATA,null));
    assertEquals(List.of(Kind.DATA,Kind.DATA),sample.steps().stream().map(Step::kind).toList());
    var bytes = WorkerPreparationCodec.write(sample).getBytes(StandardCharsets.UTF_8);
    assertEquals(sample.digest(),WorkerPreparationCodec.read(bytes,DebugFixture.class).digest());
    assertNotEquals(sample.digest(),fixture(source("2",Kind.DATA,null),source("1",Kind.DATA,null)).digest());
    assertThrows(IllegalArgumentException.class,()->fixture(source("1",Kind.DATA,null),source("1",Kind.DATA,null)));
  }

  @Test void watermarkAndSourceEndArePerInputAndMonotonic() {
    assertThrows(IllegalArgumentException.class,()->fixture(source("w",Kind.WATERMARK,4L),source("v",Kind.WATERMARK,3L)));
    assertThrows(IllegalArgumentException.class,()->fixture(source("e",Kind.INPUT_END,null),source("d",Kind.DATA,null)));
    assertThrows(IllegalArgumentException.class,()->fixture(source("i",Kind.INPUT_IDLE,null),source("d",Kind.DATA,null)));
    assertDoesNotThrow(()->fixture(source("i",Kind.INPUT_IDLE,null),source("r",Kind.INPUT_RESUME,null),
        source("w",Kind.WATERMARK,6000L),source("late",Kind.DATA,null)));
  }

  @Test void externalResponseMustReferToEarlierDataAndClockCannotRegress() {
    var released=new Step("r",Kind.RELEASE_MOCK_RESPONSE,null,null,null,"d","装配区");
    assertThrows(IllegalArgumentException.class,()->fixture(released,source("d",Kind.DATA,null)));
    assertDoesNotThrow(()->fixture(source("d",Kind.DATA,null),released));
    assertThrows(IllegalArgumentException.class,()->fixture(new Step("c",Kind.ADVANCE_PROCESSING_TIME,null,null,-1L,null,null)));
  }
}
