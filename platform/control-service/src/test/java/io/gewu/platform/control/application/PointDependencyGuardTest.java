package io.gewu.platform.control.application;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.asset.AssetManagement.Access;
import io.gewu.platform.asset.PointProduction.*;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.application.PointDependencyGuard.*;
import io.gewu.platform.control.domain.PointDependencies;
import io.gewu.platform.plan.ExecutionPlanCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class PointDependencyGuardTest {
  private static final Access WRITE = new Access(new Identity("plant"), true, Long.MAX_VALUE);

  // 工作台 SamplingCompilationTest 的五节点冻结样本，旁路 HTTP 读取 mid，点只读取 dp。
  private String sample(String name) throws IOException {
    try (var source = getClass().getResourceAsStream("/point-dependencies/scoped-" + name + ".json")) {
      return new String(Objects.requireNonNull(source).readAllBytes(), StandardCharsets.UTF_8).strip();
    }
  }

  private Publication publication(String target) throws IOException {
    var payload = sample("pressure");
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)), payload);
    return new Publication("pressure", "7", "1", frozen,
        Map.of("point", new Selection(target, Set.of(), Set.of("P101"))), null);
  }

  @Test void projectsOnlyMappedFieldAndRetainsEveryActualEffect() throws IOException {
    var publication = publication(sample("target"));
    var change = PointDependencyGuard.compile(WRITE, publication);
    var graph = new PointDependencies("plant", ExecutionPlanCodec.read(publication.frozen()));
    assertEquals(new PointDependencies.Field("calc", "row", "dp", "value"), graph.output("point"));
    assertEquals("mid", graph.output("http").fieldId());
    assertEquals(publication.frozen().digest(), change.frozenDigest());
    assertEquals(1, change.plan().writes().size());
    var write = change.plan().writes().get(0);
    assertEquals(new Key("P101", "P101.dp"), write.point());
    assertEquals("value", write.field());
    assertTrue(write.create());
    assertEquals(10, write.inputs().size());
    for (var role : List.of("inlet", "outlet")) {
      var inputs = write.inputs().stream().filter(i -> role.equals(i.role())).toList();
      assertTrue(inputs.stream().allMatch(i -> new Key("P101", "P101." + role).equals(i.point())));
      assertEquals(Set.of(Kind.VALUE, Kind.TRIGGER, Kind.VALIDITY, Kind.REQUIRED, Kind.STATE),
          inputs.stream().map(Input::kind).collect(Collectors.toSet()));
    }
  }

  @Test void cannotReplaceScopeOrOmitANodeOrBorrowAnotherSpace() throws IOException {
    var target = sample("target");
    var publication = publication(target);
    var mismatch = assertThrows(IllegalArgumentException.class, () ->
        PointDependencyGuard.compile(WRITE, publication(target.replace("P101.dp", "other"))));
    assertEquals("POINT_SCOPE_MISMATCH", mismatch.getMessage());
    assertThrows(IllegalArgumentException.class, () -> PointDependencyGuard.compile(WRITE,
        new Publication("pressure", "7", "1", publication.frozen(), Map.of(), null)));
    for (var access : List.of(new Access(WRITE.space(), false, Long.MAX_VALUE),
        new Access(new Identity("other"), true, Long.MAX_VALUE), new Access(WRITE.space(), true, 0)))
      assertThrows(SecurityException.class, () -> PointDependencyGuard.compile(access, publication));
  }
}
