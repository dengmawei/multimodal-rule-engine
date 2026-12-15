package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.packages.admission.application.AuditProjector;
import io.gewu.platform.packages.admission.domain.AdmissionStore;
import io.gewu.platform.packages.admission.domain.AdmissionStore.AuditEvent;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class AuditProjectionContractTest {
  @Test @Timeout(20)
  void remoteOutageAndLocalAcknowledgeFailureRetryOnlyTheOriginalAuditEvent() throws Exception {
    var event=new AuditEvent("event-fixture","tenant","org","operation","actor","service","START_ACCEPTED","{}");
    var visible=new AtomicBoolean(false);
    var projectionAcknowledged=new AtomicBoolean(false);
    var attempted=Collections.synchronizedList(new ArrayList<String>());
    var indexed=new ConcurrentHashMap<String,String>();
    var repository=mock(AdmissionStore.class);
    when(repository.pendingAudit(1)).thenAnswer(call -> projectionAcknowledged.get() ? List.of() : List.of(event));
    doThrow(new IllegalStateException("projection-marker-write-failed"))
        .doAnswer(call -> { projectionAcknowledged.set(true); return null; })
        .when(repository).projected(event.eventId());

    var target=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    target.createContext("/audit/",exchange -> {
      try (exchange) {
        String key=exchange.getRequestURI().getPath();
        attempted.add(key);
        if (!visible.get()) {
          exchange.sendResponseHeaders(503,-1);
          return;
        }
        String value=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
        String prior=indexed.putIfAbsent(key,value);
        exchange.sendResponseHeaders(prior==null || prior.equals(value) ? 204 : 409,-1);
      }
    });
    target.start();
    try {
      var http=HttpClient.newHttpClient();
      String origin="http://127.0.0.1:"+target.getAddress().getPort();
      AuditProjector.Sink sink=record -> {
        var request=HttpRequest.newBuilder(URI.create(origin+"/audit/"+record.eventId())).timeout(Duration.ofSeconds(3))
            .PUT(HttpRequest.BodyPublishers.ofString(record.operationId()+":"+record.eventType())).build();
        if (http.send(request,HttpResponse.BodyHandlers.discarding()).statusCode()!=204)
          throw new IOException("audit projection result unavailable");
      };
      var projector=new AuditProjector(repository);
      assertEquals(new AuditProjector.Result(0,1),projector.deliver(1,sink));
      verify(repository,never()).projected(anyString());
      assertTrue(indexed.isEmpty());

      visible.set(true);
      assertEquals(new AuditProjector.Result(0,1),projector.deliver(1,sink));
      assertFalse(projectionAcknowledged.get());
      assertEquals(Map.of("/audit/event-fixture","operation:START_ACCEPTED"),indexed);

      // 换消费实例后仍按原 eventId 补投；目标按原身份幂等，事务事实不经过业务入口重做。
      var replacement=new AuditProjector(repository);
      assertEquals(new AuditProjector.Result(1,0),replacement.deliver(1,sink));
      assertEquals(new AuditProjector.Result(0,0),replacement.deliver(1,sink));
      assertEquals(List.of("/audit/event-fixture","/audit/event-fixture","/audit/event-fixture"),attempted);
      assertEquals(Map.of("/audit/event-fixture","operation:START_ACCEPTED"),indexed);
      verify(repository,times(4)).pendingAudit(1);
      verify(repository,times(2)).projected(event.eventId());
      verifyNoMoreInteractions(repository);
    } finally {
      target.stop(0);
    }
  }
}
