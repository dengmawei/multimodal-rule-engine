package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;
import static io.gewu.platform.asset.AssetGraph.*;
import static io.gewu.platform.asset.AssetModel.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.json.WireException;
import java.util.*;
import org.junit.jupiter.api.*;

class AssetModelTest {
  private final AssetDirectory directory = AssetDirectory.empty();
  private final Spec inlet = new Spec("pump.in", "入口", "inlet", "FLOAT64", "MPa");
  private final Spec outlet = new Spec("pump.out", "出口", "outlet", "FLOAT64", "MPa");
  private final Attribute power = new Attribute("ratedPower", "FLOAT64", "kW");
  private final Version first = new Version("pump", "1", 1, true, List.of());
  private final Edge motor = new Edge(Relation.PART, "P1", "motor", "P2");

  @BeforeEach
  void seed() {
    directory.createTemplate("pump", "0", "泵", List.of(inlet));
    for (String id : List.of("P1", "P2", "P3", "P4"))
      directory.createAsset(id, "0", id, "pump", "1", List.of(new Inherited("pump.in", id + ".in")));
    directory.members("U", "0", List.of("P1"));
    directory.members("G", "0", List.of("P1", "P2"));
  }

  private void reject(String code, Runnable action) {
    assertEquals(code, assertThrows(WireException.class, action::run).diagnostic().code());
  }

  @Test
  void directPartsAreReadOnlyAndCannotBeAmbiguousOrCyclic() {
    var graph = new AssetGraph(directory, List.of(motor, new Edge(Relation.PART, "P2", "shaft", "P3")));
    var parts = graph.project(Relation.PART, "P1");
    assertEquals(List.of("P2"), parts.stream().map(Projection::owner).toList());
    assertThrows(UnsupportedOperationException.class, () -> parts.get(0).points().clear());
    reject("DUPLICATE_ROLE", () -> new AssetGraph(directory,
        List.of(motor, new Edge(Relation.PART, "P1", "motor", "P3"))));
    reject("MULTIPLE_PARENTS", () -> new AssetGraph(directory,
        List.of(motor, new Edge(Relation.PART, "P3", "motor", "P2"))));
    reject("RELATION_CYCLE", () -> new AssetGraph(directory,
        List.of(motor, new Edge(Relation.PART, "P2", "back", "P1"))));
    reject("RELATION_ENDPOINT_MISSING", () -> new AssetGraph(directory,
        List.of(new Edge(Relation.PART, "P1", "motor", "absent"))));
  }

  @Test
  void groupsDeduplicateOverlapsAndFollowOnlyOneProductionHop() {
    var tree = new Edge(Relation.TREE, "U", "line", "G");
    var graph = new AssetGraph(directory, List.of(tree, new Edge(Relation.GROUP_POINT, "U", "meter", "P4"),
        new Edge(Relation.PRODUCTION, "P1", "feeds", "P3"),
        new Edge(Relation.PRODUCTION, "P2", "feeds", "P3"),
        new Edge(Relation.PRODUCTION, "P3", "feeds", "P4")));
    assertEquals(new Scope(List.of("P1"), List.of("P1", "P2"), List.of("P1", "P2", "P3")), graph.scope("U"));
    assertEquals("P4", graph.project(Relation.GROUP_POINT, "U").get(0).owner());
    assertEquals(List.of("P1"), directory.group("U", "1").members());
    reject("INVALID_GROUP_OWNER", () -> new AssetGraph(directory,
        List.of(new Edge(Relation.GROUP_POINT, "U", "meter", "P1"))));
    reject("RELATION_CYCLE", () -> new AssetGraph(directory,
        List.of(tree, new Edge(Relation.TREE, "G", "parent", "U"))));
  }

  @Test
  void definitionsAreAppendOnlyAndValuesRequireExplicitConfirmation() {
    var template = directory.templates().get("pump");
    var request = new ReleaseRequest("pump", "1", List.of(outlet), List.of(power), false);
    var second = publish(template, first, request);
    assertEquals(new Version("pump", "2", 2, false, List.of(power)), second);
    reject("DUPLICATE_POINT", () -> publish(template, first,
        new ReleaseRequest("pump", "1", List.of(inlet), List.of(), false)));
    reject("DUPLICATE_ATTRIBUTE", () -> publish(template, first,
        new ReleaseRequest("pump", "1", List.of(), List.of(power, power), false)));
    reject("ATTRIBUTE_MISSING", () -> validate(second, Map.of()));
    reject("UNEXPECTED_ATTRIBUTE", () -> validate(first, Map.of("ratedPower", "75")));
    for (var bad : List.of("NaN", "1e999", "75kW", ""))
      reject("INVALID_ATTRIBUTE_VALUE", () -> validate(second, Map.of("ratedPower", bad)));
    validate(second, Map.of("ratedPower", "75"));
  }

  @Test
  void upgradeCanSkipRevisionsButCannotReplaceAnExtensionOrRemapExistingPoints() {
    var asset = directory.asset("P1", "1");
    var target = new Version("pump", "3", 2, true, List.of(power));
    var template = new Template("pump", "泵", "3", List.of(inlet, outlet));
    var request = new Upgrade("P1", "1", "3", List.of(new Inherited("pump.out", "P1.out")));
    assertEquals(List.of(new Point("P1.out", "pump.out", "出口", "outlet", "FLOAT64", "MPa", null)),
        additions(template, asset, first, target, request));
    reject("UPGRADE_REQUIRED", () -> additions(template, asset, target, first, request));
    reject("POINT_SET_MISMATCH", () -> additions(template, asset, first, target,
        new Upgrade("P1", "1", "3", List.of(new Inherited("pump.in", "P1.new")))));
    directory.extend(asset, new Extension("P1.extra", "出口", "outlet", "FLOAT64", "MPa"));
    reject("EXTENSION_CONFLICT", () -> additions(template, directory.asset("P1", "2"), first, target, request));
  }

  @Test
  void viewerCannotApplyPreviewsOrFreeze() {
    var viewer = new AssetManagement.Access(new Identity("plant"), false, Long.MAX_VALUE);
    var service = new AssetManagement(null, null);
    assertThrows(SecurityException.class, () -> service.upgrade(viewer, null, true));
    assertThrows(SecurityException.class, () -> service.relation(viewer, "1", motor, true, true));
    assertThrows(SecurityException.class, () -> service.confirm(viewer, "P1", "1", Map.of()));
    assertThrows(SecurityException.class, () -> service.freezeModel(viewer, "U", "1", "1", "pump", Map.of()));
  }
}
