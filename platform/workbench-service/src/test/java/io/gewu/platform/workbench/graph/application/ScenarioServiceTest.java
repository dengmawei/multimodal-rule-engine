package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.workbench.graph.application.PointTrials.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static org.junit.jupiter.api.Assertions.*;

class ScenarioServiceTest {
  private static Member member(String id, double value) {
    var sample = new Sample("device", id, "point", "de", 0, "1000", value);
    return new Member(id, "VALID", sample);
  }

  private static Report report(String node, Step... steps) {
    return new Report("graph","1","plan",node,"group","snapshot",List.of(steps));
  }

  private static Step complete(String second, double observed) {
    var output = new Output("group",observed,"V3",List.of(new Target("A","7")));
    var first = member("a",10);
    return new Step(0,"sample",first.sample(),List.of(first,member(second,40)),true,observed,output);
  }

  @Test void requiresIndependentMeanAndWholeGraphCoverage() {
    var waiting = new Step(0,"sample",null,List.of(),false,null,null);
    var correct = complete("b",25);
    assertTrue(ScenarioService.verified(report(null,waiting,correct)));
    assertFalse(ScenarioService.verified(report("output",correct)));
    assertFalse(ScenarioService.verified(report(null,waiting)));
    assertFalse(ScenarioService.verified(report(null,correct,complete("b",24))));
    assertFalse(ScenarioService.verified(report(null,complete("a",25))));
  }

  @Test void exactNumericValiditySurvivesCanonicalization() {
    assertTrue(TemperatureTemplate.supportedValidity("{\"validForMillis\":1.5E+4}"));
    assertTrue(TemperatureTemplate.supportedValidity("{\"validForMillis\":15000}"));
    assertFalse(TemperatureTemplate.supportedValidity("{\"validForMillis\":15000.00000000000001}"));
    assertFalse(TemperatureTemplate.supportedValidity("{\"validForMillis\":\"15000\"}"));
  }

  @Test void rebuildsOnlyPinnedPackagesWithoutAuthorityOrPlan() {
    var types = List.of("gewu.point.input","gewu.member.association","gewu.set.mean","gewu.result.output");
    var template = new TemperatureTemplate(types.stream().map(type ->
        new GraphPackageBinding(PreparedGraphSnapshot.digest(List.of(type)).value(),type,7)).toList());
    var restored = decode(write(template),TemperatureTemplate.class);
    var initial = restored.initial("独立规则","source","1");
    var graph = input("check","0",initial.title(),initial.graphJson(),initial.editorStateJson());
    assertEquals(template.packages(),graph.bindings());
    assertEquals(3,graph.graph().edges().size());
    for (var node : graph.graph().nodes()) {
      var config = read(node.configJson());
      for (String field : List.of("snapshot","members","groupId","sourceInstanceId","targets","ruleVersion"))
        assertFalse(config.has(field));
    }
    assertEquals("PARTIAL",initial.analysisState());
    assertNull(GraphPlanStorage.plan(initial.analysisJson()));
    assertFalse(GraphPlanStorage.view(initial.analysisJson()).has("templateSource"));
    assertEquals("source",read(initial.analysisJson()).path("templateSource").path("templateId").asString());
    assertThrows(GraphException.class,()->new TemperatureTemplate(template.packages().subList(0,3)));
  }
}
