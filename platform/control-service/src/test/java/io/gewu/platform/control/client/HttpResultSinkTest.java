package io.gewu.platform.control.client;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.application.PartitionDelivery.Finding;
import io.gewu.platform.plan.ResultDelivery.Attempt;
import io.gewu.platform.plan.ResultDelivery.Target;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HttpResultSinkTest {
  @Test void onlyMatchingProofConfirmsAndGetFailuresCannotRejectAPut() throws Exception {
    var target = new Target(new Identity("A"), new Revision("7"));
    byte[] body = "30".getBytes(UTF_8);
    var effect = new Identity("effect-" + "a".repeat(64));
    var attempt = new Attempt(target, effect, PackageDigest.ofBytes(body), 1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var proof = ControlJson.write(Map.of("targetId", "A", "effectId", effect.value(),
        "payloadDigest", attempt.payloadDigest().value(), "receiptId", "receipt-1"));
    record Response(int code, String body) {}
    var replies = new java.util.concurrent.ConcurrentLinkedQueue<Response>();
    server.createContext("/effects/" + effect.value(), exchange -> {
      try (exchange) {
        var reply = replies.remove();
        exchange.getRequestBody().readAllBytes();
        var bytes = reply.body().getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.code(), bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    try {
      var sink = new HttpResultSink(target, "http://127.0.0.1:" + server.getAddress().getPort(),
          "a".repeat(40), Duration.ofSeconds(3));
      assertThrows(IllegalArgumentException.class, () -> sink.put(attempt, new byte[0]));
      replies.add(new Response(403, "{}"));
      assertEquals(Finding.REJECTED, sink.put(attempt, body).finding());
      replies.add(new Response(409, "{}"));
      assertEquals(Finding.CONFLICT, sink.put(attempt, body).finding());
      for (int code : new int[] {403, 404, 503, 202}) {
        replies.add(new Response(code, proof));
        assertEquals(Finding.UNKNOWN, sink.query(attempt).finding());
      }
      for (var bad : new String[] {proof.replace("A", "B"), proof.replace(effect.value(), "other"),
          proof.replace(attempt.payloadDigest().value(), "wrong")}) {
        replies.add(new Response(200, bad));
        assertEquals(Finding.CONFLICT, sink.query(attempt).finding());
      }
      replies.add(new Response(200, proof + "{}"));
      assertEquals(Finding.UNKNOWN, sink.query(attempt).finding());
      replies.add(new Response(200, proof));
      assertEquals(new Identity("receipt-1"), sink.query(attempt).receipt().receiptId());
      assertTrue(replies.isEmpty());
    } finally {
      server.stop(0);
    }
  }
}
