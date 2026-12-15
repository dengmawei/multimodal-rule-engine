package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.Revision;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StageRevisionDigestTest {
  @Test
  void sameBusinessRevisionKeepsItsDigestAcrossDeliveryAndTraceIdentities() {
    var original = event("first", "trace-a", "TRUE");
    var repeated = event("second", "trace-b", "TRUE");
    assertEquals(MyBatisStageExchange.revisionDigest(original), MyBatisStageExchange.revisionDigest(repeated));
    assertNotEquals(MyBatisStageExchange.revisionDigest(original),
        MyBatisStageExchange.revisionDigest(event("third", "trace-c", "FALSE")));
  }

  private static EventRecord event(String delivery, String trace, String condition) {
    var at = new TimestampValue(1, 0);
    var group = new TextValue("G1");
    var payload = new ObjectValue(Map.of("groupId", group, "effectiveTime", at, "condition", new TextValue(condition)));
    var update = new OutputRecord("condition", group, at, payload, new Quality(Set.of("GOOD"), null, List.of()),
        new RecordChange.Upsert(new Identity("G1"), new Revision("1")));
    return new EventRecord(new Identity(delivery), update, Map.of("trigger", new Identity(trace)));
  }
}
