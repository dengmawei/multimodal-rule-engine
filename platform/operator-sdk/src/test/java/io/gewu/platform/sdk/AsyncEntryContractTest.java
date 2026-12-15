package io.gewu.platform.sdk;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PublicValue;
import org.junit.jupiter.api.Test;

class AsyncEntryContractTest {
  @Test
  void optionalHostEntryAndCallbackUseOnlyPublicValues() throws Exception {
    var access = assertDoesNotThrow(() -> OperatorContext.class.getMethod("async"));
    assertTrue(access.isDefault());
    var request = access.getReturnType().getMethod("request", String.class, PublicValue.class, PublicValue.class);
    assertEquals(void.class, request.getReturnType());
    var work = Class.forName("io.gewu.platform.sdk.AsyncWorkContext");
    for (var method : work.getMethods())
      assertFalse(java.util.Set.of(OperatorContext.class, TimerAccess.class, StateAccess.class,
          OutputCollector.class).contains(method.getReturnType()));
  }
}
