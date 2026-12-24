package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.workbench.graph.application.PointTrials.*;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.GraphScenarioMapper;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Map;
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

  private static TemperatureTemplate template(long generation) {
    var types = List.of("gewu.point.input","gewu.member.association","gewu.set.mean","gewu.result.output");
    return new TemperatureTemplate(types.stream().map(type ->
        new GraphPackageBinding(PreparedGraphSnapshot.digest(List.of(type)).value(),type,generation)).toList());
  }

  @Test void legacyAndNewVersionsKeepTheirOwnPackagesAndRoleMappings() {
    var first = template(7);
    var next = template(8);
    var history = TemperatureTemplate.versions(write(List.of(Map.of("packages",first.packages()),next)));
    assertEquals(List.of(first,next),history);
    assertEquals(history,TemperatureTemplate.versions(write(history)));
    assertEquals("7",history.get(0).nodes().get(0).get("catalogGeneration"));
    assertEquals("8",history.get(1).nodes().get(0).get("catalogGeneration"));
    var roles = history.get(0).definition().roles();
    assertEquals("temperature",roles.get("driveTemperature").field());
    assertEquals("associate",roles.get("pumpGroup").nodeId());
    assertEquals("mean",roles.get("meanC").field());
    assertEquals(List.of("ruleVersion","targets"),roles.get("meanC").bindingFields());
    assertThrows(UnsupportedOperationException.class,roles::clear);
  }

  @Test void refusesUnknownDefinitionsInsteadOfTreatingThemAsLegacy() {
    String versions = write(List.of(template(7)));
    assertThrows(GraphException.class,()->TemperatureTemplate.versions(versions.replace("reading","private")));
    assertThrows(GraphException.class,()->TemperatureTemplate.versions(versions.replace("15000","30000")));
    assertThrows(GraphException.class,()->TemperatureTemplate.versions(
        "[{\"packages\":"+write(template(7).packages())+",\"definition\":null}]"));
    assertThrows(GraphException.class,()->TemperatureTemplate.versions(
        write(List.of(Map.of("packages",template(7).packages(),"secretKey","private")))));
  }

  @Test void upgradeUsesRealSourceAndOriginalPackageEvenWhenAdoptingNewDefaults() {
    var actor = new GraphActor("tenant", "org", "space", "author", "service", Long.MAX_VALUE, true);
    var mapper = mock(GraphScenarioMapper.class);
    var scenarios = new ScenarioService(null, null, null, null, mapper, null, java.time.Clock.systemUTC());
    var versions = write(List.of(template(7), template(8)));
    when(mapper.published(actor, "source")).thenReturn(
        new GraphScenarioMapper.Template("source", "author", "均温", "ACTIVE", versions));
    var base = template(7).initial("均温", "source", "1", null);
    for (var action : List.of("local", "latest")) {
      String editor = write(Map.of("parameterUpgrade",
          Map.of("templateId", "source", "original", "1", "revision", "2", "choice", action)));
      var keep = input("save", "0", base.title(), base.graphJson(), editor);
      scenarios.verifyUpgrade(actor, base, keep);
      var replaced = template(8).initial("均温", "source", "2", null);
      var wrong = input("save", "0", base.title(), replaced.graphJson(), editor);
      assertEquals("TEMPLATE_PARAMETER_INVALID", assertThrows(GraphException.class,
          () -> scenarios.verifyUpgrade(actor, base, wrong)).code());
      assertThrows(GraphException.class, () -> scenarios.verifyUpgrade(actor, PreparedGraphSnapshot.empty("空"), keep));
    }
    when(mapper.published(actor, "source")).thenReturn(
        new GraphScenarioMapper.Template("source", "author", "均温", "DISABLED", versions));
    var choice = Map.of("templateId", "source", "original", "1", "revision", "2", "choice", "latest");
    var draft = input("save", "0", base.title(), base.graphJson(), write(Map.of("parameterUpgrade", choice)));
    assertEquals("TEMPLATE_DISABLED", assertThrows(GraphException.class,
        () -> scenarios.verifyUpgrade(actor, base, draft)).code());
  }

  @Test void copyRequiresOriginalParameterNodeAndExactPackage() {
    var recipe = template(7);
    var graph = recipe.initial("独立规则","source","1",null).graphJson();
    recipe.verifyParameterSource(graph);
    for (String changed : List.of(graph.replace("associate","replacement"),
        graph.replace(recipe.packages().get(1).digest(),recipe.packages().get(0).digest()),
        template(8).initial("独立规则","source","1",null).graphJson())) {
      var error = assertThrows(GraphException.class,()->recipe.verifyParameterSource(changed));
      assertEquals("TEMPLATE_PARAMETER_INVALID",error.code());
    }
  }

  @Test void onlyDeclaredParameterCanBeApplied() {
    var recipe = template(7);
    var accepted = read("[{\"id\":\"validForMillis\",\"value\":\"15000\"}]");
    var draft = recipe.initial("第一组","source","1",accepted);
    assertEquals(recipe.initial("第二组","source","1",null).graphJson(),draft.graphJson());
    for (var overrides : List.of("[]","null",write(List.of(accepted.get(0),accepted.get(0))),
        write(accepted).replace("15000","15001"),write(accepted).replace("validForMillis","grantId"))) {
      var error = assertThrows(GraphException.class,()->recipe.initial("规则","source","1",read(overrides)));
      assertEquals(422,error.status());
      assertEquals("TEMPLATE_PARAMETER_INVALID",error.code());
    }
  }

  @Test void rebuildsOnlyPinnedPackagesWithoutAuthorityOrPlan() {
    var template = template(7);
    var restored = decode(write(template),TemperatureTemplate.class);
    var initial = restored.initial("独立规则","source","1",null);
    var graph = input("check","0",initial.title(),initial.graphJson(),initial.editorStateJson());
    assertEquals(template.packages(),graph.bindings());
    assertEquals(3,graph.graph().edges().size());
    for (var node : graph.graph().nodes()) {
      var config = read(node.configJson());
      for (var role : restored.definition().roles().values()) {
        if (role.nodeId().equals(node.nodeId())) {
          for (String field : role.bindingFields()) assertFalse(config.has(field),field);
        }
      }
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
