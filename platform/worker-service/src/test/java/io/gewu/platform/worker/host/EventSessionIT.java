package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.plan.EventChannel.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.client.RuntimeControlClient;
import io.gewu.platform.worker.api.PreparationController;
import io.gewu.platform.worker.config.PreparationConfiguration.Local;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class EventSessionIT {
  @Test void authenticatedTransportAndExactStart(@TempDir Path root) throws Exception {
    var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    try (var fixture = new EventGraphFixture(root, id("source"), "window");
         var ledger = new PreparationLedger(fixture.request.host(), 1)) {
      var request = fixture.request;
      var token = UUID.randomUUID().toString();
      var host = request.host();
      var origin = URI.create("http://127.0.0.1:" + http.getAddress().getPort());
      var client = new RuntimeControlClient(host, () -> origin, token, Duration.ofSeconds(5));
      var runtime = fixture.runtime(ledger, client);
      var local = new Local(root, host.sdkDigest(), token);
      var controller = new PreparationController(ledger, null, local, new MockEnvironment(),
          Optional.empty(), Optional.of(runtime), Optional.empty());
      var mvc = MockMvcBuilders.standaloneSetup(controller).build();
      String path = "/internal/worker/event/reserve";
      assertEquals(403, mvc.perform(post(path).contentType("application/json"))
          .andReturn().getResponse().getStatus());
      var response = mvc.perform(post(path).contentType("application/json")
          .header("X-Gewu-Worker-Control-Authorization", "Bearer " + token)
          .content(EventStateCodec.bytes(request))).andReturn().getResponse();
      assertEquals(200, response.getStatus(), response.getContentAsString());
      var prepared = WorkerPreparationCodec.read(response.getContentAsByteArray(), Prepared.class);
      var writers = new ArrayList<SamplingChannel.Writer>();
      for (var item : prepared.origins()) writers.add(new SamplingChannel.Writer(item.head(), 1,
          id("control-" + writers.size()), item.format(), writers.size(), 0));
      var storage = new SamplingChannel.Storage("plant", "window", request.command().plan().planFingerprint().value(),
          "cluster", "source", 0, 0, "journal", "journal-id", 15000, null, 4, 16777216);
      var start = new Start(host, prepared.receipt(), storage, writers, System.currentTimeMillis() + 60000, "topic", 4,
          List.of(new Mark("P101", 4, 10000, 10000, "first"), new Mark("P102", 4, 10000, 10000, "second")));
      var calls = new AtomicInteger();
      http.createContext("/internal/control/runtime/event", exchange -> {
        try (exchange) {
          if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("X-Gewu-Worker-Control-Authorization"))
              || !Arrays.equals(EventStateCodec.bytes(start), exchange.getRequestBody().readAllBytes())
              || calls.incrementAndGet() > 2) {
            exchange.sendResponseHeaders(403, -1);
            return;
          }
          var digest = calls.get() == 1 ? start.digest() : request.fingerprint();
          var body = EventStateCodec.bytes(new RuntimeControlClient.Reply(digest, null));
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
      });
      http.start();
      client.event(start);
      assertEquals("RUNTIME_CONTROL_REPLY_MISMATCH", assertThrows(IllegalStateException.class,
          () -> client.event(start)).getMessage());
      assertEquals("FENCED_WRITER", assertThrows(SecurityException.class, () -> client.event(start)).getMessage());
    } finally {
      http.stop(0);
    }
  }

  @Test void frozenPlanAndCommands(@TempDir Path root) throws Exception {
    try (var fixture = new EventGraphFixture(root, id("source"), "window");
         var ledger = new PreparationLedger(fixture.request.host(), 1)) {
      var request = fixture.request;
      var host = request.host();
      var client = new RuntimeControlClient(host, () -> fail("预留不得取得写权"),
          UUID.randomUUID().toString(), Duration.ofSeconds(1));
      var events = fixture.prepare(ledger, client);
      var key = new Key(host, request.command());
      assertEquals(request.format(), events.format(key));
      assertThrows(IllegalStateException.class, () -> ledger.requireSampling(host, request.command()));
      assertThrows(IllegalStateException.class, () -> events.format(new Key(
          new IdentityProof("worker", "foreign", host.sdkDigest()), request.command())));
      var value = events.reserve(WorkerPreparationCodec.read(EventStateCodec.bytes(request), Reserve.class));
      assertEquals(value, events.reserve(request));
      assertEquals(value, events.origins(key));
      assertEquals(3, value.origins().size());
      assertEquals(2, value.origins().get(0).cells().size());
      assertEquals(1, value.origins().get(2).cells().size());

      try (var paths = Files.walk(root)) {
        Files.delete(paths.filter(path -> path.toString().endsWith(".seed")).findFirst().orElseThrow());
      }
      assertEquals("EVENT_RESTORE_GAP", assertThrows(IOException.class, () -> events.origins(key)).getMessage());
      assertEquals(value.receipt(), events.release(key));
      assertEquals(value.receipt(), events.release(key));
      assertThrows(IllegalStateException.class, () -> events.reserve(request));
    }
  }
}
