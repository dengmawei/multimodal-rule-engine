package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.control.domain.SampleExecution.Captured;
import io.gewu.platform.control.domain.SampleExecution.Effect;
import io.gewu.platform.control.domain.SampleTermination.Report;
import io.gewu.platform.json.EventRecordJsonCodec;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 只投影已持久捕获的公开字段。原事件和原摘要继续由运行、交付与恢复使用。 */
public final class SampleResultPolicy {
  private static final JsonMapper JSON=JsonMapper.builder().build();
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private static final String OUTSIDE_REPORT_MILLIS = "outsideReportMillis";
  private static final Set<String> META=Set.of("entityKey","eventTime","quality","recordKind","change");
  private static final Set<String> SCALARS=Set.of("boolean","text","int32","int64","decimal","float64","timestamp","null");
  private final Set<String> fields;

  public record Reader(String tenantId,String orgId,String spaceId,String actorId,String serviceActor,long validUntilMillis) {
    public Reader {
      for(var id:List.of(tenantId,orgId,spaceId,actorId,serviceActor)) new Identity(id);
      if(validUntilMillis<=0) throw new IllegalArgumentException("START_IDENTITY_EXPIRY_REQUIRED");
    }
  }

  private SampleResultPolicy(Set<String> fields) { this.fields=Set.copyOf(fields); }

  public static SampleResultPolicy parse(String configured) {
    if(configured.isBlank()) return new SampleResultPolicy(Set.of());
    var parsed=new HashSet<String>();
    for(var item:configured.split(",",-1)) {
      String path=item.trim();
      if(!META.contains(path) && !path.matches("(payload|trace)\\.[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}"))
        throw new IllegalArgumentException("SAMPLE_RESULT_FIELD_INVALID");
      if(!parsed.add(path) || parsed.size()>32) throw new IllegalArgumentException("SAMPLE_RESULT_FIELDS_INVALID");
    }
    return new SampleResultPolicy(parsed);
  }

  /** 转试算需要资产、原时间及角色值。各角色仍须逐一通过载荷白名单。 */
  public boolean trialInputAllowed() {
    return fields.containsAll(Set.of("entityKey", "eventTime")) && fields.stream().anyMatch(f -> f.startsWith("payload."));
  }

  public boolean enabled() { return !fields.isEmpty(); }

  public void requireField(String field) {
    if(!fields.contains("payload."+field)) throw new RunStartException("SAMPLE_RESULT_FIELD_FORBIDDEN",403);
  }

  public Captured project(Captured capture) {
    return new Captured(capture.frame(),capture.effects().stream().map(this::project).toList());
  }

  public Report project(Report report) {
    return new Report(report.runId(),report.runScope(),report.runSpecFingerprint(),report.manifestDigest(),
        report.manifestRecords(),report.acceptedPositions(),report.capturedPositions(),report.totalEffects(),report.truncated(),
        report.evidence(),report.termination(),report.effects().stream().map(this::project).toList());
  }

  public Effect project(Effect original) {
    var payload = projectPayload(original.eventPayload());
    if (payload.equals(original.eventPayload())) return original;
    // 遮蔽字段时同时移除原摘要，避免借摘要验证低熵的隐去值。
    return new Effect(original.operationId(),original.sourcePosition(),original.outputPosition(),original.eventId(),
        original.effectId(),null,payload);
  }

  public String projectPayload(String original) {
    var event=JSON.readTree(original);
    var projected=JSON.createObjectNode();
    // 保留稳定输出身份；业务实体、事件时间、质量、载荷和追踪均按白名单逐项投影。
    projected.set("eventId",event.required("eventId"));
    var trace=projected.putObject("trace");
    event.required("trace").properties().forEach(entry -> {
      if(fields.contains("trace."+entry.getKey())) trace.set(entry.getKey(),entry.getValue());
    });
    var value=event.required("value");
    var output=projected.putObject("value");
    for(var path:META) {
      if(fields.contains(path) && (!path.equals("entityKey") || scalar(value.required(path))))
        output.set(path,value.required(path));
    }
    var payload=output.putObject("payload");
    payload.put("kind","object");
    var properties=payload.putObject("data").putObject("values");
    var originalFields = value.required("payload").required("data").required("values");
    boolean quantityReport = "periodQuantityReport".equals(value.path("recordKind").asText());
    originalFields.properties().forEach(entry -> {
      if (quantityReport && OUTSIDE_REPORT_MILLIS.equals(entry.getKey())) return;
      if(fields.contains("payload."+entry.getKey()) && scalar(entry.getValue()))
        properties.set(entry.getKey(),entry.getValue());
    });
    if (quantityReport && fields.contains("payload." + OUTSIDE_REPORT_MILLIS)) {
      Long millis = outsideReportMillis(original, originalFields.path("outsideReport"));
      if (millis != null) {
        properties.putObject(OUTSIDE_REPORT_MILLIS).put("kind", "int64")
            .putObject("data").put("value", millis.toString());
      }
    }
    return projected.equals(event) ? original : JSON.writeValueAsString(projected);
  }

  /** 班次可在分析范围两端各有一段范围外区间，查询只授权其毫秒总长。 */
  private static Long outsideReportMillis(String originalEvent, JsonNode encoded) {
    var intervals = encoded.path("data").path("values");
    if (!intervals.isArray() || intervals.size() > 2) return null;

    try {
      // 使用原事件的契约读取历史捕获，允许合法的旧字段顺序；查询不重编码持久材料。
      if (!(EVENTS.decode(originalEvent).payload().values().get("outsideReport") instanceof ListValue ranges)) {
        return null;
      }
      long total = 0;
      long previousEnd = Long.MIN_VALUE;
      for (var range : ranges.values()) {
        if (!(range instanceof ObjectValue interval)
            || !(interval.values().get("start") instanceof TimestampValue start)
            || !(interval.values().get("end") instanceof TimestampValue end)
            || !new TextValue("OUTSIDE_ANALYSIS_RANGE").equals(interval.values().get("reason"))
            || start.nanoAdjustment() % 1_000_000 != 0 || end.nanoAdjustment() % 1_000_000 != 0) return null;

        long from = start.instant().toEpochMilli();
        long to = end.instant().toEpochMilli();
        if (from < previousEnd || to <= from) return null;
        total = Math.addExact(total, Math.subtractExact(to, from));
        previousEnd = to;
      }
      return total;
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      // 缺少可解释的原始材料时保留其他授权字段，不产生零时长结论。
      return null;
    }
  }

  private static boolean scalar(JsonNode value) { return SCALARS.contains(value.path("kind").asText()); }
}
