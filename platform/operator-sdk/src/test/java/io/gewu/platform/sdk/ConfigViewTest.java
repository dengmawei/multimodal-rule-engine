package io.gewu.platform.sdk;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PublicValue.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ConfigViewTest {
  @Test
  void exposesDeclaredPublicValuesWithoutInventingDefaults() {
    var c = new ConfigView(new ObjectValue(Map.of("x", NullValue.INSTANCE)));
    assertTrue(c.field("x").present());
    assertFalse(c.field("y").present());
    assertEquals(NullValue.INSTANCE, c.field("x").value());
  }
}
