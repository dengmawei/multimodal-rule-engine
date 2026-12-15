package io.gewu.platform.worker;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.plan.SampleState;
import org.junit.jupiter.api.Test;

class SampleStateTest {
  @Test void keysAreScopedByDomainAndDoNotCollapseText() {
    var first=SampleState.key("devices",new TextValue("D1"));
    assertEquals(first,SampleState.key("devices",new TextValue("D1")));
    assertNotEquals(first,SampleState.key("devices",new TextValue("D2")));
    assertNotEquals(first,SampleState.key("groups",new TextValue("D1")));
    assertThrows(IllegalArgumentException.class,() -> SampleState.key("devices",new TextValue("")));
  }
}
