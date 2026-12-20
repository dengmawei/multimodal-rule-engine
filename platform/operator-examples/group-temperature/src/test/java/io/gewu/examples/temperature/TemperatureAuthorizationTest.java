package io.gewu.examples.temperature;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.sdk.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class TemperatureAuthorizationTest {
  private final Identity group = new Identity("G1");
  private final Identity target = new Identity("A");
  private final PackageDigest digest = PackageDigest.ofBytes(new byte[] {1});
  private final String snapshot = """
      {"spaceId":"plant-a","groupId":"G1","revision":"1","contentDigest":"%s"}
      """.formatted(digest.value());

  private static ObjectValue config(String json) {
    return new ConfigurationJsonCodec().canonicalize(json).value();
  }

  private ResourceSnapshot relation(String... grants) {
    return new ResourceSnapshot(group, ResourceSnapshot.Kind.RELATION, digest, config("""
        {"spaceId":"plant-a","revision":"1","points":{"P101":"bp101de","P102":"bp102de"},
        "sourceInstanceId":"topic-instance-7","streamId":"pump-temperature","streamRevision":"1",
        "parserRevision":"3","fieldPath":"properties.de","templatePointId":"pump.driveTemperature"}
        """), Set.of(grants));
  }

  @Test void sourceCannotSubstituteAStreamOrUseGroupReadAsStreamAccess() {
    var source = new PointSource.Planner();
    var json = """
        {"sourceInstanceId":"topic-instance-7","streamId":"pump-temperature","streamRevision":"1",
        "parserRevision":"3","fieldPath":"properties.de","templatePointId":"pump.driveTemperature","snapshot":%s}
        """.formatted(snapshot);
    var resources = Map.of(group, relation("group.read","stream.read"));
    assertEquals(Map.of(group, digest), source.dependencies(config(json), resources));
    assertThrows(IllegalArgumentException.class, () ->
        source.dependencies(config(json), Map.of(group, relation("group.read"))));
    for (var replacement : List.of(json.replace("plant-a","foreign"), json.replace("topic-instance-7","another"),
        json.replace("properties.de","properties.nde"), json.replace("pump-temperature","other-stream"),
        json.replace(digest.value(), PackageDigest.ofBytes(new byte[0]).value())))
      assertThrows(IllegalArgumentException.class, () -> source.dependencies(config(replacement), resources));
  }

  @Test void duplicateOrReplacedMemberCannotChangeTheDenominator() {
    var planner = new MemberAssociation.Planner();
    var json = """
        {"groupId":"G1","members":["P101","P102"],"snapshot":%s}
        """.formatted(snapshot);
    assertFalse(planner.validateConfig(new ConfigView(config(json.replace("P102","P101")))).valid());
    assertThrows(IllegalArgumentException.class, () ->
        planner.dependencies(config(json.replace("P102","P103")), Map.of(group, relation("group.read"))));
  }

  @Test void eachOutputNeedsItsOwnAuthorizedRevision() {
    var planner = new ResultSink.Planner();
    var value = config("""
        {"ruleVersion":"V3","targets":[{"id":"A","bindingRevision":"7"}],"publish":"EVERY_RESULT"}
        """);
    var authorized = new ResourceSnapshot(target, ResourceSnapshot.Kind.EXTERNAL_RESOURCE, digest,
        config("{\"bindingRevision\":\"7\"}"), Set.of("result.publish"));
    assertEquals(Map.of(target,digest), planner.dependencies(value, Map.of(target,authorized)));
    var denied = new ResourceSnapshot(target, authorized.kind(), digest, authorized.description(), Set.of());
    var changed = new ResourceSnapshot(target, authorized.kind(), digest,
        config("{\"bindingRevision\":\"8\"}"), authorized.permittedActions());
    for (var invalid : List.of(denied, changed))
      assertThrows(IllegalArgumentException.class, () -> planner.dependencies(value, Map.of(target,invalid)));
  }
}
