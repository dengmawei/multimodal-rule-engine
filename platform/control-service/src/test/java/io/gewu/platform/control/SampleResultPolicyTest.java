package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleExecution.Effect;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.json.EventRecordJsonCodec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SampleResultPolicyTest {
  private static final String EVENT="""
      {"eventId":"event","trace":{"parent":"origin","private":"secret-trace"},
       "value":{"change":"APPEND","entityKey":{"kind":"text","data":{"value":"secret-device"}},
       "eventTime":{"epochSeconds":"1735689600","nanoAdjustment":0},
       "payload":{"kind":"object","data":{"values":{
       "temperature":{"kind":"decimal","data":{"value":"26.85"}},
       "diagnostic":{"kind":"object","data":{"values":{"token":{"kind":"text","data":{"value":"secret-nested"}}}}},
       "secret":{"kind":"text","data":{"value":"secret-value"}}}}},
       "quality":{"flags":["ORIGINAL_VALID"],"origins":[]},"recordKind":"measurement"}}
      """;

  @Test void onlyGrantedScalarFieldsAndExplicitMetadataLeaveTheService() {
    var policy=SampleResultPolicy.parse("payload.temperature,payload.diagnostic,trace.parent");
    var result=policy.project(new Effect("operation",1,1,"event","effect","raw-fingerprint",EVENT));
    var projected=JsonMapper.builder().build().readTree(result.eventPayload());
    assertEquals("26.85",projected.at("/value/payload/data/values/temperature/data/value").asText());
    assertEquals("origin",projected.at("/trace/parent").asText());
    assertFalse(projected.path("value").has("entityKey"));
    assertFalse(projected.path("value").has("eventTime"));
    assertFalse(projected.path("value").has("quality"));
    assertFalse(result.eventPayload().contains("secret"));
    assertNull(result.eventDigest(),"a restricted view exposes no digest of the complete original");
    assertEquals(403,assertThrows(RunStartException.class,()->policy.requireField("secret")).status());
    assertDoesNotThrow(()->policy.requireField("temperature"));
  }

  @Test void unsetOrWildcardFieldsDoNotAuthorizePayloadUse() {
    assertFalse(SampleResultPolicy.parse("").enabled());
    assertThrows(IllegalArgumentException.class,()->SampleResultPolicy.parse("payload.*"));
    assertThrows(IllegalArgumentException.class,()->SampleResultPolicy.parse("payload.temperature,payload.temperature"));
  }

  @Test void meterCoverageProjectsOnlyAnExplicitlyAuthorizedDuration() {
    var json = JsonMapper.builder().build();
    var codec = new EventRecordJsonCodec();
    var report = json.readTree(codec.encode(meterReport(List.of(outsideRange(0, 28_200)))));
    String pointer = "/value/payload/data/values";

    var scalarOnly = SampleResultPolicy.parse("payload.outsideReport");
    assertTrue(json.readTree(scalarOnly.projectPayload(report.toString())).at(pointer).isEmpty());
    var policy = SampleResultPolicy.parse("payload.outsideReportMillis");
    var projected = json.readTree(policy.projectPayload(report.toString())).at(pointer);
    assertEquals("28200000", projected.at("/outsideReportMillis/data/value").asText());
    assertEquals("int64", projected.at("/outsideReportMillis/kind").asText());
    assertFalse(projected.has("outsideReport"));

    var empty = json.readTree(policy.projectPayload(codec.encode(meterReport(List.of()))));
    assertEquals("0", empty.at(pointer + "/outsideReportMillis/data/value").asText());
    var overlapping = codec.encode(meterReport(List.of(outsideRange(0, 10), outsideRange(9, 20))));
    assertFalse(json.readTree(policy.projectPayload(overlapping)).at(pointer).has("outsideReportMillis"));
    ((ObjectNode) report.at(pointer)).remove("outsideReport");
    assertFalse(json.readTree(policy.projectPayload(report.toString())).at(pointer).has("outsideReportMillis"));
  }

  @Test void meterCoverageReadsValidEventFieldsStoredInADifferentOrder() {
    var json = JsonMapper.builder().build();
    var codec = new EventRecordJsonCodec();
    var event = meterReport(List.of(outsideRange(0, 28_200)));
    var wire = json.readTree(codec.encode(event));
    String pointer = "/value/payload/data/values";
    var intervalFields = (ObjectNode) wire.at(pointer + "/outsideReport/data/values/0/data/values");
    intervalFields.set("end", intervalFields.remove("end"));
    assertEquals(event, codec.decode(wire.toString()));

    var policy = SampleResultPolicy.parse("payload.outsideReportMillis");
    var projected = json.readTree(policy.projectPayload(wire.toString())).at(pointer);
    assertEquals("28200000", projected.at("/outsideReportMillis/data/value").asText());
    assertFalse(projected.has("outsideReport"));
  }

  private static ObjectValue outsideRange(long startSeconds, long endSeconds) {
    return new ObjectValue(Map.of("start", new TimestampValue(startSeconds, 0),
        "end", new TimestampValue(endSeconds, 0), "reason", new TextValue("OUTSIDE_ANALYSIS_RANGE")));
  }

  private static EventRecord meterReport(List<PublicValue> outside) {
    var record = new OutputRecord("periodQuantityReport", new TextValue("meter"), new TimestampValue(28_200, 0),
        new ObjectValue(Map.of("outsideReport", new ListValue(outside))),
        Quality.unknown(), new RecordChange.Append());
    return new EventRecord(new Identity("shift-result"), record, Map.of());
  }
}
