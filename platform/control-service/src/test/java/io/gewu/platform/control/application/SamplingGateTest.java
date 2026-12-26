package io.gewu.platform.control.application;

import static io.gewu.platform.control.domain.PointRule.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SamplingGate;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class SamplingGateTest {
  @Test void fullLayoutBoundToCurrentSessionAndEpochOnly() throws Exception {
    String payload;
    try (var source = getClass().getResourceAsStream("/point-dependencies/scoped-pressure.json")) {
      payload = new String(Objects.requireNonNull(source).readAllBytes(), StandardCharsets.UTF_8).strip();
    }
    var frozen = new ExecutionPlanCodec.Frozen(PackageDigest.ofBytes(payload.getBytes(StandardCharsets.UTF_8)), payload);
    var fingerprint = ExecutionPlanCodec.read(frozen).planFingerprint().value();
    var scope = new Scope("tenant", "org", "plant", "service");
    var release = new Material("release", "actor", "pressure", "7", fingerprint,
        frozen.digest().value(), payload, "", "V7");
    var host = new IdentityProof("worker", "session", "sha256:" + "a".repeat(64));
    var run = release.forRun("actor");
    var state = new State(scope, "pressure", 2, release, run, Status.RUNNING, null, 1, "worker", "session");
    var command = SamplingGate.command(scope, run, host, "prepare");
    var layout = InitialUnitPreparation.Layout.from(command);
    var ready = new InitialUnitPreparation.Ready("prepare", "session", command.digest(), layout.digest());
    var gate = SamplingGate.issue(state, command, host, ready, 100);
    assertEquals(5, gate.permits().size());
    var first = gate.permits().get(0);
    gate.require(host, first, 99);
    assertThrows(RunStartException.class, () -> gate.require(host, first, 100));
    assertThrows(RunStartException.class,
        () -> gate.require(new IdentityProof("worker", "other", host.sdkDigest()), first, 99));

    var stage = SamplingPlan.compile(command.plan()).nodes().stream()
        .filter(node -> node.nodeId().equals("point")).findFirst().orElseThrow().stageId();
    var asset = new Identity("P101");
    var spaceId = new Identity("plant");
    var writes = List.of(new SamplingActivation.Output(new Identity(stage), new Identity("point"),
        new Identity("point"), new Revision("7"), new MultiRoleSnapshot.BusinessPointKey(spaceId, asset,
            new Identity("P101.dp")), "value", List.of(
            new MultiRoleSnapshot.BusinessPointKey(spaceId, asset, new Identity("P101.inlet")),
            new MultiRoleSnapshot.BusinessPointKey(spaceId, asset, new Identity("P101.outlet")))));
    var full = new SamplingActivation(host, ready, gate.permits(), 100, writes);
    full.verify(command, layout, 99);
    assertThrows(IllegalArgumentException.class, () -> full.verify(command, layout, 100));
    var partial = new SamplingActivation(host, ready, gate.permits().subList(1, 5), 100, writes);
    assertThrows(IllegalArgumentException.class, () -> partial.verify(command, layout, 99));
    var mixed = new ArrayList<>(gate.permits());
    mixed.set(1, new PartitionCommit.Permit(first.partition(), 2, first.permitId()));
    assertThrows(IllegalArgumentException.class,
        () -> new SamplingActivation(host, ready, mixed, 100, writes).verify(command, layout, 99));
    var split = SamplingGate.issue(state, command, host, ready, 100, 2, null);
    var grant = new SamplingActivation(host, ready, split.permits(), 100, writes);
    grant.verify(command, layout, 99);
    assertEquals(10, split.permits().size());
    for (var unit : layout.units()) {
      var pair = split.permits().stream().filter(p -> p.partition().stageId().value().equals(unit.stageId())).toList();
      assertEquals(2, pair.size());
      assertTrue(grant.routes(pair.get(0), new Identity("P101")));
      assertFalse(grant.routes(pair.get(1), new Identity("P101")));
      assertTrue(grant.routes(pair.get(1), new Identity("P102")));
    }
    var missing = new SamplingActivation(host, ready, split.permits().subList(1, 10), 100, writes);
    assertThrows(IllegalArgumentException.class, () -> missing.verify(command, layout, 99));
    var foreign = new InitialUnitPreparation.Ready("prepare", "other", command.digest(), layout.digest());
    assertThrows(IllegalArgumentException.class, () -> SamplingGate.issue(state, command, host, foreign, 100));
  }
}
