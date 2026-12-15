package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.control.application.RunAuditProjector;
import io.gewu.platform.control.application.RunAuditProjector.Event;
import io.gewu.platform.control.application.RunAuditProjector.Repository;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.client.HttpRunAuditTarget;
import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunStartMapper;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class RunAuditProjectorTest {
  private static final String FIRST="14582a7f-20ca-44f8-8082-2515cd3b4bf0";
  private static final String SECOND="b82988db-b82d-4208-821b-cbd1ed9f478f";
  private static final Duration RETRY=Duration.ofSeconds(3);

  @Test void remoteFailureDefersOnlyTheOriginalEventAndDoesNotPreventLaterEvents() throws Exception {
    var original=event(FIRST);
    var following=event(SECOND);
    var store=mock(Repository.class);
    when(store.pending(2)).thenReturn(List.of(original,following),List.of(original),List.of());
    var applied=new ConcurrentHashMap<String,JsonNode>();
    var calls=new CopyOnWriteArrayList<String>();
    var methods=new CopyOnWriteArrayList<String>();
    var bearerHeaders=new CopyOnWriteArrayList<String>();
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/audit-events/",exchange -> {
      String id=exchange.getRequestURI().getPath().substring("/audit-events/".length());
      calls.add(id);
      methods.add(exchange.getRequestMethod());
      bearerHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
      try {
        if (id.equals(FIRST) && calls.size()==1) {
          exchange.sendResponseHeaders(503,-1);
          return;
        }
        var event=ControlJson.read(exchange.getRequestBody().readAllBytes(),JsonNode.class);
        applied.putIfAbsent(id,event);
        exchange.getResponseHeaders().set("X-Gewu-Audit-Event-Id",id);
        exchange.sendResponseHeaders(204,-1);
      } finally {
        exchange.close();
      }
    });
    server.start();
    try {
      var target=target(server);
      var projector=new RunAuditProjector(store,target,2,RETRY);
      assertEquals(new RunAuditProjector.Result(1,1),projector.deliver());
      verify(store).defer(FIRST,RETRY);
      verify(store,never()).confirm(FIRST);
      verify(store).confirm(SECOND);
      assertEquals(new RunAuditProjector.Result(1,0),new RunAuditProjector(store,target,2,RETRY).deliver());
      assertEquals(new RunAuditProjector.Result(0,0),projector.deliver());
      verify(store).confirm(FIRST);
      assertEquals(List.of(FIRST,SECOND,FIRST),calls);
      assertEquals(List.of("PUT","PUT","PUT"),methods);
      assertTrue(bearerHeaders.stream().allMatch(("Bearer "+"a".repeat(32))::equals));
      assertEquals(Map.of(FIRST,"START_ACCEPTED",SECOND,"START_ACCEPTED"),Map.of(
          FIRST,applied.get(FIRST).path("eventType").asText(),SECOND,applied.get(SECOND).path("eventType").asText()));
      assertEquals("2026-12-01T04:00:00Z",applied.get(FIRST).path("createdAt").asText());
      assertEquals(FIRST,applied.get(FIRST).path("eventId").asText());
    } finally {
      server.stop(0);
    }
  }

  @Test void persistenceReadsOnlyDueFactsAndUpdatesProjectionColumns() throws Exception {
    var source=mock(DataSource.class);
    var configuration=ControlPersistence.sessions(source).getConfiguration();
    String prefix=RunStartMapper.class.getName()+".";
    var pending=configuration.getMappedStatement(prefix+"pendingRunAudit").getBoundSql(Map.of("limit",3));
    assertEquals(List.of("limit"),pending.getParameterMappings().stream().map(mapping -> mapping.getProperty()).toList());
    assertTrue(pending.getSql().contains("projection_confirmed_at IS NULL"));
    assertTrue(pending.getSql().contains("projection_retry_after<=CURRENT_TIMESTAMP(6)"));
    assertFalse(pending.getSql().contains("FOR UPDATE"));
    var confirmation=configuration.getMappedStatement(prefix+"confirmRunAuditProjection").getBoundSql(Map.of("id",FIRST));
    assertTrue(confirmation.getSql().contains("SET projection_confirmed_at=CURRENT_TIMESTAMP(6)"));
    assertTrue(confirmation.getSql().contains("event_id=? AND projection_confirmed_at IS NULL"));
    var retry=configuration.getMappedStatement(prefix+"deferRunAuditProjection")
        .getBoundSql(Map.of("id",FIRST,"micros",3_000_000L));
    assertTrue(retry.getSql().contains("SET projection_retry_after=TIMESTAMPADD"));
    assertTrue(retry.getSql().contains("event_id=? AND projection_confirmed_at IS NULL"));
    verifyNoInteractions(source);
  }

  @Test void projectionCanLimitReadsAndBothWritesToTheSameSpace() throws Exception {
    var source=mock(DataSource.class);
    var configuration=ControlPersistence.sessions(source).getConfiguration();
    String prefix=RunStartMapper.class.getName()+".";
    var scoped=Map.of("spaceId","approved-space","id",FIRST,"limit",3,"micros",3_000_000L);
    for (String statement : List.of("pendingRunAudit","confirmRunAuditProjection","deferRunAuditProjection")) {
      var sql=configuration.getMappedStatement(prefix+statement).getBoundSql(scoped);
      assertTrue(sql.getSql().contains("AND space_id=?"),statement);
      assertTrue(sql.getParameterMappings().stream().anyMatch(mapping -> mapping.getProperty().equals("spaceId")),statement);
      assertFalse(sql.getSql().contains("approved-space"),statement);
    }
    verifyNoInteractions(source);
  }

  @Test void acceptanceRequiresExactEventAndConfirmationFailureReplaysSameBytes() throws Exception {
    var store=mock(Repository.class);
    when(store.pending(1)).thenReturn(List.of(event(FIRST)),List.of(event(FIRST)),List.of(event(FIRST)));
    doThrow(new IllegalStateException("confirmation unavailable")).doNothing().when(store).confirm(FIRST);
    var applies=new ConcurrentHashMap<String,JsonNode>();
    var requests=new CopyOnWriteArrayList<byte[]>();
    var exchanges=new AtomicInteger();
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/audit-events/"+FIRST,exchange -> {
      try {
        byte[] payload=exchange.getRequestBody().readAllBytes();
        requests.add(payload);
        var body=ControlJson.read(payload,JsonNode.class);
        applies.putIfAbsent(FIRST,body);
        exchange.getResponseHeaders().set("X-Gewu-Audit-Event-Id",exchanges.getAndIncrement()==0 ? SECOND : FIRST);
        exchange.sendResponseHeaders(204,-1);
      } finally {
        exchange.close();
      }
    });
    server.start();
    try {
      var target=target(server);
      var projector=new RunAuditProjector(store,target,1,RETRY);
      assertEquals(new RunAuditProjector.Result(0,1),projector.deliver());
      verify(store,never()).confirm(FIRST);
      assertThrows(IllegalStateException.class,projector::deliver);
      assertEquals(new RunAuditProjector.Result(1,0),new RunAuditProjector(store,target,1,RETRY).deliver());
      verify(store,times(2)).confirm(FIRST);
      assertEquals(3,requests.size());
      for (byte[] request : requests) assertArrayEquals(requests.get(0),request);
      assertEquals(1,applies.size());
    } finally {
      server.stop(0);
    }
  }

  private static Event event(String id) {
    return new Event(id,"operation","tenant","org","space","actor","service","START_ACCEPTED",
        Instant.parse("2026-12-01T04:00:00Z"));
  }

  private static HttpRunAuditTarget target(HttpServer server) {
    return new HttpRunAuditTarget("http://127.0.0.1:"+server.getAddress().getPort(),"a".repeat(32),Duration.ofSeconds(1));
  }
}
