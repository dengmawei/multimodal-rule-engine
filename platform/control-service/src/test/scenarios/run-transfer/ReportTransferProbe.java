package io.gewu.examples.metershift;

import static io.gewu.examples.metershift.ReportHost.*;
import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.TransferChecks.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.contracts.RuntimeCommit.Authority;
import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.verifier.PlanningProcess;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;

/** 只在样本类路径上消费已发布的表计和区间报告，不把示例包或 Worker 引入控制服务依赖。 */
public final class ReportTransferProbe {
  public static void main(String[] args) throws Exception {
    var probe = new ReportArchiveTest();
    probe.temp = Files.createTempDirectory(Path.of("target"), "transfer-");
    var calendar = calendar(2);
    var points = List.of("M01", "P101").stream().map(key -> new MeteringScope.Point(id(key),
        MeteringScope.Direction.IMPORT, "kWh", MeteringScope.MultiplierOwner.SOURCE,
        BigDecimal.TEN, Set.of(id(key)), true, Set.of())).toList();
    probe.assets = resources(points, calendar, segment(calendar, 0, 6));
    var report = Path.of("verify/gewu-interval-report-1.0.0.zip");
    var zip = PackageDigest.ofBytes(Files.readAllBytes(report));
    assertEquals("sha256:8d12672e405b87320e2e2decd8783b1e35ac1f8f57585cbac17cfc7a517821af", zip.value());
    try (var delta = probe.plan(ReportArchiveTest.DELTA, null); var shift = probe.plan(report, View.SHIFT);
         var day = probe.plan(report, View.NATURAL_DAY)) {
      var compiled = new ReportAdmission().compile(delta, shift, day, points);
      var scope = new Scope(compiled.space(), compiled.graph().rules(), id("run"));
      var sdk = PlanningProcess.currentExplodedOrPlainJars().sdkDigest();
      var session = new IdentityProof("worker", "session", sdk.value());
      var reference = probe.assets.get(REF.resourceId()).contentDigest();
      var branches = List.of(new Branch(shift.node().nodeId(), reference, calendar, Set.of(View.SHIFT)),
          new Branch(day.node().nodeId(), reference, calendar, Set.of(View.NATURAL_DAY)));
      var codec = new CodecRef(DIGEST, new Manifest.Codec("state", "PUBLIC_VALUE_CODEC_V1",
          "fixture.Host", "1", new PackagePath("state.json")), DIGEST);
      var plan = Plan.freeze(scope, id("v1"), compiled, sdk, codec, branches);
      var next = Plan.freeze(scope, id("v2"), compiled, sdk, codec, branches);
      assertEquals(zip, plan.packages().get("SHIFT"));
      assertEquals(zip, plan.packages().get("NATURAL_DAY"));
      var reserved = new Reservation(session, compiled.fingerprint(), plan.packages(), 4, 10000000, 256, 4096);
      var start = new Command(scope, id("start"), 0, Operation.START, plan.version(),
          compiled.fingerprint(), session, null, null, true);
      var actor = id("operator");
      var live = decide(actor, State.empty(), start,
          new Prepared(plan, reserved, Map.of(), images(scope, plan), 2048)).state();
      assertEquals(4, live.grants().size());
      System.out.println("delta=" + delta.node().packageDigest().value() + " report=" + zip.value());

      for (long at : List.of(SHIFT, DAY)) {
        var cuts = new HashMap<Slot, Cut>();
        for (var grant : live.grants()) {
          var authority = new Authority(grant.origin().head(), grant.epoch(), grant.permit(), Map.of(), codec, null);
          cuts.put(grant.slot(), new Cut(session, authority, grant.origin(), at));
        }
        var prepared = new Prepared(next, reserved, cuts, images(scope, next), 2048);
        var change = new Command(scope, id("switch-" + at), 1, Operation.SWITCH, next.version(),
            compiled.fingerprint(), session, null, at, true);
        if (at == SHIFT) {
          var reason = assertThrows(Refused.class, () -> decide(actor, live, change, prepared)).getMessage();
          assertEquals("NO_COMMON_BOUNDARY/NATURAL_DAY/NATURAL_DAY", reason);
          System.out.println("at=" + at + " rejected=" + reason);
        } else {
          var after = decide(actor, live, change, prepared).state();
          assertEquals(4, after.grants().size());
          assertTrue(after.grants().stream().allMatch(g -> g.epoch() == 2));
          System.out.println("at=" + at + " accepted=SWITCH grants=" + after.grants().size() + " epoch=2");
        }
      }
    }
  }

  private static Map<Slot, Image> images(Scope scope, Plan plan) {
    var images = new HashMap<Slot, Image>();
    for (var slice : plan.slices()) {
      var head = new Boundary(slice.slot().at(scope, plan.version()), 0, 0, DIGEST);
      var cells = slice.keys().stream().map(key -> new Cell(key, DIGEST)).toList();
      images.put(slice.slot(), new Image(head, Map.of(), plan.codec(), DIGEST, DIGEST, DIGEST,
          cells, List.of(), Set.of(), Set.of(), false, false));
    }
    return images;
  }
}
