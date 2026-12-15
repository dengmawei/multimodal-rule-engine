package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.evidenceConnection;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.plan.SampleRound;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 通过时间运行的正式入口复验目标回执，故障只作用于本例拥有的进程。 */
final class PeriodDeliveryVerifier {
  @FunctionalInterface interface HttpCall {
    JsonNode exchange(String method, String url, String token, Object body, int status) throws Exception;
  }

  @FunctionalInterface interface Restart { Map<String, Long> restart() throws Exception; }
  @FunctionalInterface interface Observe { void read(String phase, JsonNode effect) throws Exception; }

  private final HttpCall http;
  private final ReceiptTargetFixture target;
  private final Restart control;
  private final Observe observation;

  PeriodDeliveryVerifier(HttpCall http, ReceiptTargetFixture target, Restart control) {
    this(http, target, control, (phase, effect) -> {});
  }

  PeriodDeliveryVerifier(HttpCall http, ReceiptTargetFixture target, Restart control, Observe observation) {
    this.http = http;
    this.target = target;
    this.control = control;
    this.observation = observation;
  }

  Map<String, Object> verify(String startUrl, String execution, String operation, String user, String unauthorized,
      JsonNode captured, boolean noTargetLookup) throws Exception {
    String base = execution + "/delivery";
    String scoped = startUrl + "/results/" + operation + "/time/delivery";
    assertTrue(target.puts().isEmpty());
    var facts = new LinkedHashMap<String, Object>();
    var initial = get(base, user, 200);
    assertEquals(4, initial.path("pending").asInt());
    assertEquals(initial, get(scoped, user, 200));
    get(scoped, unauthorized, 403);
    code(post(execution + "/finish", user, 409), "TIME_DELIVERY_TARGET_CONFIRMATION_PENDING");

    String first = initial.required("firstPendingEffectId").asText();
    var later = new ArrayList<String>();
    for (var row : captured.required("effects")) {
      if (!first.equals(row.required("effectId").asText())) later.add(row.required("effectId").asText());
    }
    code(post(base + "/" + later.get(0) + "/advance", user, 409), "TIME_DELIVERY_ORDER_BLOCKED");
    assertTrue(target.puts().isEmpty());

    String firstPath = base + "/" + first;
    var unknown = post(firstPath + "/advance", user, 202);
    assertState(unknown, "UNKNOWN");
    assertTrue(unknown.required("receiptId").isNull());
    assertEquals(first, unknown.required("effectId").asText());
    assertEquals(1, target.appliedEffects());
    assertEquals(1, target.puts().size());
    assertPersisted(operation, unknown);
    facts.put("lostTargetResponse", unknown);
    observation.read("delivery-unknown", unknown);
    facts.put("dispatcherAfterLostResponse", control.restart());
    assertEquals(unknown, get(scoped + "/" + first, user, 200));

    // 目标重启仍能按原效果查到已经应用的写入；派发方不能用新标识重发。
    long priorTarget = target.pid();
    target.stopForFailure();
    assertEquals(unknown, post(firstPath + "/advance", user, 202));
    target.start();
    assertNotEquals(priorTarget, target.pid());
    facts.put("targetAfterLostResponse", Map.of("previous", priorTarget, "current", target.pid()));
    if (noTargetLookup) return verifyUnsupportedLookup(facts, scoped, execution, firstPath, operation, user, unknown);

    var observed = post(firstPath + "/advance", user, 202);
    assertState(observed, "TARGET_OBSERVED");
    assertEquals(unknown.required("attemptId"), observed.required("attemptId"));
    assertPersisted(operation, observed);
    assertEquals(1, target.puts().size());
    facts.put("localReceiptBeforeProtection", observed);
    facts.put("dispatcherAfterLocalReceipt", control.restart());

    target.stopForFailure();
    assertEquals(observed, post(firstPath + "/advance", user, 202));
    code(post(execution + "/finish", user, 409), "TIME_DELIVERY_TARGET_CONFIRMATION_PENDING");
    target.start();
    var acknowledged = post(firstPath + "/advance", user, 200);
    assertState(acknowledged, "ACKNOWLEDGED");
    assertEquals(observed.required("receiptId"), acknowledged.required("receiptId"));
    assertPersisted(operation, acknowledged);
    assertEquals(1, target.puts().size());

    var all = new ArrayList<JsonNode>();
    all.add(acknowledged);
    while (all.size() < 4) {
      String next = get(base, user, 200).required("firstPendingEffectId").asText();
      var path = base + "/" + next + "/advance";
      assertState(post(path, user, 202), "TARGET_OBSERVED");
      var complete = post(path, user, 200);
      assertState(complete, "ACKNOWLEDGED");
      assertPersisted(operation, complete);
      all.add(complete);
    }
    var finished = get(scoped, user, 200);
    assertEquals(4, finished.required("acknowledged").asInt());
    observation.read("delivery-ack", acknowledged);
    assertTrue(finished.required("firstPendingEffectId").isNull());
    assertEquals(4, target.appliedEffects());
    assertEquals(all.stream().map(effect -> effect.required("effectId").asText() + " " + effect.required("attemptId").asText()).toList(),
        target.puts());
    for (var item : all) {
      String id = item.required("effectId").asText();
      String raw = target.applied(id);
      assertEquals(SampleRound.hash(raw), item.required("payloadDigest").asText());
      assertEquals(post(base + "/" + id + "/advance", user, 200), get(scoped + "/" + id, user, 200));
    }
    assertEquals(4, target.puts().size());
    assertTrue(target.queries().stream().filter(first::equals).count() >= 2);
    facts.put("deliveryFinal", finished);
    facts.put("acknowledged", all);
    facts.put("originalTargetPuts", target.puts());
    facts.put("originalTargetQueries", target.queries());
    return facts;
  }

  private Map<String, Object> verifyUnsupportedLookup(Map<String, Object> facts, String scoped, String execution,
      String firstPath, String operation, String user, JsonNode unknown) throws Exception {
    // 目标守护进程明确拒绝查询，重复 PUT 会产生额外效果。原控制责任必须保持可解释而不再发送。
    String first = unknown.required("effectId").asText();
    assertEquals(unknown, post(firstPath + "/advance", user, 202));
    assertEquals(unknown, post(firstPath + "/advance", user, 202));
    assertEquals(List.of(first, first), target.rejectedQueries());
    assertEquals(List.of(first + " " + unknown.required("attemptId").asText()), target.puts());
    assertEquals(1, target.appliedEffects());
    assertEquals(unknown.required("payloadDigest").asText(), SampleRound.hash(target.applied(first)));
    assertPersisted(operation, unknown);
    code(post(execution + "/finish", user, 409), "TIME_DELIVERY_TARGET_CONFIRMATION_PENDING");
    var retained = get(scoped, user, 200);
    assertEquals(1, retained.required("unknown").asInt());
    assertEquals(3, retained.required("pending").asInt());
    assertEquals(0, retained.required("acknowledged").asInt());
    assertEquals(first, retained.required("firstPendingEffectId").asText());
    facts.put("retainedDelivery", retained);
    facts.put("originalTargetPuts", target.puts());
    facts.put("targetRejectedQueries", target.rejectedQueries());
    facts.put("appliedEffects", target.appliedEffects());
    return facts;
  }

  private JsonNode get(String path, String user, int status) throws Exception {
    return http.exchange("GET", path, user, null, status);
  }

  private JsonNode post(String path, String user, int status) throws Exception {
    return http.exchange("POST", path, user, null, status);
  }

  private static void assertState(JsonNode result, String state) { assertEquals(state, result.required("state").asText()); }
  private static void code(JsonNode failure, String code) { assertEquals(code, failure.required("code").asText()); }

  private static void assertPersisted(String operation, JsonNode progress) throws Exception {
    try (var db = evidenceConnection()) {
      db.setReadOnly(true);
      try (var sql = db.prepareStatement("SELECT state,attempt_id,receipt_id,frame_digest,payload_digest FROM "
          + "task_time_delivery_effect WHERE operation_id=? AND effect_id=?")) {
        sql.setString(1, operation);
        sql.setString(2, progress.required("effectId").asText());
        try (var row = sql.executeQuery()) {
          assertTrue(row.next());
          assertEquals(progress.required("state").asText(), row.getString("state"));
          assertEquals(progress.required("attemptId").asText(), row.getString("attempt_id"));
          assertEquals(progress.required("receiptId").asText(null), row.getString("receipt_id"));
          assertEquals(progress.required("frameDigest").asText(), row.getString("frame_digest"));
          assertEquals(progress.required("payloadDigest").asText(), row.getString("payload_digest"));
          assertFalse(row.next());
        }
      }
    }
  }
}
