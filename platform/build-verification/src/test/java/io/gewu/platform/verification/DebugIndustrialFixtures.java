package io.gewu.platform.verification;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.plan.DebugFixture.*;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 与工业专题同一组业务输入和数值预期，驱动只经工作台调试接口。 */
final class DebugIndustrialFixtures {
  private static final long ORIGIN = PeriodApplicationsIT.time(0).instant().toEpochMilli();
  private static final List<String> MEMBERS = List.of("D1","D2");

  private static JsonNode source(String id) throws Exception {
    return JsonMapper.builder().build().readTree(Files.readString(SourcePolicy.root().resolve(
        "evidence/s3/qa-wp11-wp13-prep-20261204/三模板固定夹具.json"))).required(id);
  }
  private static Expected expect(String kind,String key,String field,PublicValue value) {
    return new Expected(kind,key,field,new PublicValueJsonCodec().encodeTagged(value),1);
  }
  private static Step data(String id,String partition,String event) {
    return new Step(id,Kind.DATA,partition,event,null,null,null);
  }
  private static Step mark(String key,long w) {
    return new Step("w-"+key,Kind.WATERMARK,key,null,w,null,null);
  }
  private static Step end(String key) {
    return new Step("end-"+key,Kind.INPUT_END,key,null,null,null,null);
  }
  private static DecimalValue decimal(String text) { return new DecimalValue(new BigDecimal(text).setScale(6)); }

  static DebugFixture grid() throws Exception {
    var fixture=source("WP11");
    var steps=new ArrayList<Step>();
    for (var row:fixture.required("samples")) {
      String id=row.get(0).asText(), device=row.get(1).asText();
      steps.add(data(id,device,PeriodApplicationsIT.event(id,device,row.get(2).asLong(),
          new BigDecimal(row.get(3).asText()),row.get(4).asText())));
    }
    long h=ORIGIN+40000;
    MEMBERS.forEach(p->steps.add(mark(p,h)));
    MEMBERS.forEach(p->steps.add(end(p)));
    var expected=fixture.at("/expected/means").valueStream().map(n->expect("grid-temperature-metric","G1",
        "meanTemperature",decimal(n.asText()))).toList();
    return new DebugFixture(MEMBERS,ORIGIN,h,null,steps,expected,16);
  }

  static DebugFixture alarm() {
    var steps=new ArrayList<Step>();
    for (String p:MEMBERS) {
      boolean first=p.equals("D1");
      for (int at:List.of(0,70000)) {
        String id=p+"-"+at;
        var kelvin=new BigDecimal(first ? at==0?"363.15":"353.15" : at==0?"361.15":"355.15");
        steps.add(data(id,p,PeriodApplicationsIT.event(id,p,at,kelvin,"GOOD")));
      }
    }
    MEMBERS.forEach(p->steps.add(mark(p,ORIGIN+200000)));
    var expected=List.of(expect("temperature-alarm","G1","transition",new TextValue("TRIGGERED")),
        expect("temperature-alarm","G1","transition",new TextValue("RECOVERED")),
        expect("temperature-alarm","G1","effectiveTime",PeriodApplicationsIT.time(60000)),
        expect("temperature-alarm","G1","effectiveTime",PeriodApplicationsIT.time(70000)));
    return new DebugFixture(MEMBERS,ORIGIN,ORIGIN+200000,null,steps,expected,16);
  }

  static DebugFixture calendar(boolean mode,long start,long h) throws Exception {
    var fixture=source(mode?"WP13":"WP12");
    var steps=new ArrayList<Step>();
    var expected=new ArrayList<Expected>();
    int revision=0;
    for (var row:fixture.required(mode?"snapshots":"readings")) {
      String id=row.get(0).asText();
      String event=mode?PeriodApplicationsIT.modeSnapshot(id,"E1",row.get(1).asLong(),row.get(2).asBoolean(),
          row.get(3).asBoolean(),++revision):PeriodApplicationsIT.encodeMeterReading(row);
      steps.add(data(id,"p0",event));
    }
    steps.add(mark("p0",h));
    steps.add(end("p0"));
    if (mode) {
      fixture.at("/expected/durationMs").properties().forEach(e->expected.add(expect("periodModeReport","E1",
          e.getKey().toLowerCase(Locale.ROOT)+"Millis",new Int64Value(e.getValue().asLong()))));
    } else {
      for (String field:List.of("firstShiftKnown","secondShiftKnown")) expected.add(expect("periodQuantityReport",
          "M1","knownQuantity",decimal(fixture.required("expected").required(field).asText())));
      expected.add(expect("periodQuantityReport","M1","unknownMillis",new Int64Value(600000)));
    }
    return new DebugFixture(List.of("p0"),start,h,null,steps,expected,16);
  }
}
