package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.json.PublicValueJsonCodec;
import io.gewu.platform.plan.DebugFixture;
import io.gewu.platform.plan.DebugRun;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DebugReportsTest {
  private static final String TEXT = new PublicValueJsonCodec().encodeTagged(new TextValue("东区"));
  private static final String SHA = PackageDigest.ofBytes(new byte[0]).value();
  private static final DebugRun.Binding BINDING = new DebugRun.Binding("s","space","g","1",SHA,SHA,SHA,SHA,null);
  private static final DebugRun.Status STATUS = new DebugRun.Status(BINDING,2,1,"COMPLETED","op","scope",null,"RELEASED");

  private static DebugFixture fixture(int count) {
    var expected = new DebugFixture.Expected("area","D42","areaName",TEXT,count);
    return new DebugFixture(List.of("line"),0,10,null,List.of(),List.of(expected),4);
  }

  private static DebugRun.Effect effect(boolean visible) {
    var fields = visible ? Map.of("areaName",GraphDocuments.read(TEXT)) : Map.of();
    var value = Map.of("recordKind","area","entityKey", Map.of("kind","text","data",Map.of("value","D42")),
        "payload", Map.of("data",Map.of("values",fields)));
    return new DebugRun.Effect("a","node","DATA",GraphDocuments.write(Map.of("value",value)));
  }

  private static DebugRun.Observation observation(boolean truncated, boolean visible) {
    return new DebugRun.Observation(STATUS,"COMPLETED","PARTIAL","COMPLETE",truncated ? 3 : 1,
        truncated,List.of(effect(visible)),List.of());
  }

  @Test void exactCountAndBusinessCoverageAreSeparate() {
    var report = DebugReports.evaluate(null, fixture(1), observation(false,true));
    assertEquals("PASSED", report.assertionStatus());
    assertEquals("PARTIAL", report.businessCompleteness());
    assertEquals("FAILED", DebugReports.evaluate(null, fixture(2), observation(false,true)).assertionStatus());
  }

  @Test void redactionAndTruncationLeaveExactAssertionsOpen() {
    assertEquals("INCONCLUSIVE", DebugReports.evaluate(null, fixture(0), observation(false,false)).assertionStatus());
    assertEquals("INCONCLUSIVE", DebugReports.evaluate(null, fixture(1), observation(true,true)).assertionStatus());
    assertEquals("FAILED", DebugReports.evaluate(null, fixture(0), observation(true,true)).assertionStatus());
  }

  @Test void absenceOfAssertionsCannotPass() {
    var empty = new DebugFixture(List.of("D42"),0,10,null,List.of(),List.of(),1);
    assertEquals("NOT_EVALUATED",DebugReports.evaluate(null,empty,observation(false,true)).assertionStatus());
  }
}
