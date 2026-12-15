package io.gewu.platform.control.application;

import io.gewu.platform.plan.DebugRun.Effect;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DebugDriverPolicyTest {
  @Test void qualityAndCoverageRequireIndependentVisibleEvidence() {
    for (var sample : List.of(new String[]{"periodModeReport","5000"},new String[]{"periodQuantityReport","600000"})) {
      var event = """
          {"value":{"recordKind":"%s","quality":{"flags":["GOOD"]},"payload":{"data":{"values":{
          "unknownMillis":{"kind":"int64","data":{"value":"%s"}},"completeness":{"kind":"text","data":{"value":"PARTIAL"}}
          }}}}}
          """.formatted(sample[0],sample[1]);
      assertEquals("PARTIAL",DebugSessionDriver.business(List.of(new Effect("e",null,null,event)),true,false,false));
    }
    var hidden=new Effect("e",null,null,"{\"value\":{\"recordKind\":\"periodModeReport\",\"quality\":{\"flags\":[\"GOOD\"]}}}");
    assertEquals("UNKNOWN",DebugSessionDriver.business(List.of(hidden),true,false,false));
    var good=new Effect("good",null,null,"{\"value\":{\"recordKind\":\"temperature\",\"quality\":{\"flags\":[\"GOOD\"]}}}");
    assertEquals("COMPLETE",DebugSessionDriver.business(List.of(good),true,false,false));
    assertEquals("UNKNOWN",DebugSessionDriver.business(List.of(good),true,false,true));
    assertEquals("PARTIAL",DebugSessionDriver.business(List.of(good),true,true,false));
  }
}
