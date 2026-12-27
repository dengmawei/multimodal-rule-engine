package io.gewu.platform.worker.host;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.client.RuntimeControlClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MeterSessionIT {
  @Test void fixedParentAndSharedReportPackage(@TempDir Path root) throws Exception {
    try (var graph = new MeterGraphFixture(root, new Identity("kafka.test.source"), "meter");
         var ledger = new PreparationLedger(graph.request.host(), 1)) {
      var request = graph.request;
      var remote = new RuntimeControlClient(request.host(), () -> fail("预留不调用写权"),
          UUID.randomUUID().toString(), Duration.ofSeconds(1));
      var session = graph.runtime(ledger, remote, Clock.systemUTC()).events();
      var key = new EventChannel.Key(request.host(), request.command());
      assertEquals(3, request.command().bindings().size());
      var prepared = session.reserve(request);
      assertEquals(4, prepared.origins().size());
      assertEquals(prepared, session.reserve(request));
      assertEquals(prepared, session.meterOrigins(key));
      assertThrows(SecurityException.class, () -> session.releaseAlarm(key));
      assertThrows(SecurityException.class, () -> session.origins(key));
      assertEquals(prepared.receipt(), session.releaseMeter(key));
      assertThrows(IllegalStateException.class, () -> session.reserve(request));
    }
  }
}
