package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.sdk.StateDescriptor;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.worker.host.SamplingGraphFixture.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 仅在 PowerPublicationIT 成功之后显式执行。逐份回读工作台原件，不在 Worker 测试里重建业务图。 */
class PowerPublishedProbe {
  record Export(String tenantId, String orgId, String spaceId, String graphId, String graphRevision,
                String planFingerprint, String payloadDigest, String payload, String resources, String admission) {}

  @Test void reservePublishedRevision(@TempDir Path root) throws Exception {
    var dir = Path.of("../workbench-service/target");
    var row = WorkerPreparationCodec.read(Files.readAllBytes(dir.resolve("power-publication.json")), Export.class);
    var frozen = new ExecutionPlanCodec.Frozen(new PackageDigest(row.payloadDigest()), row.payload());
    var plan = ExecutionPlanCodec.read(frozen);
    assertEquals(row.planFingerprint(), plan.planFingerprint().value());
    assertEquals("plant", row.spaceId());
    var resources = WorkerPreparationCodec.read(row.resources().getBytes(UTF_8), SamplingResources.class);
    assertTrue(resources.outputs().isEmpty());
    var ref = resources.snapshots().get(0);
    var snapshot = Files.readString(dir.resolve("power-snapshot.json"));
    var binding = new AssetBindingSnapshotJsonCodec().readAny(snapshot, ref,
        new AssetBindingSnapshot.ReadScope(SPACE, Set.of(ref.groupId())));
    var proofs = WorkerPreparationCodec.read(row.admission().getBytes(UTF_8), SamplingAdmission.class).receipts();
    var caps = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1", "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.VALUE");
    var target = new OperatorPlanAdmission.Target(caps, Set.of(new OperatorPlanAdmission.Format(
        StateDescriptor.Kind.VALUE, id("public-value-json"), REV)), Set.of(id("default")), Map.of(), Set.of(), true);
    var capacity = new SamplingAdmission.Capacity(1, 1, 1, 65536, 128, 2048, 64);
    var compiled = PowerChannel.compile(plan, binding, proofs, target, capacity);

    var catalog = new FixtureCatalog(root, caps, plan.nodes().get(0).connector().profile().value());
    var zips = EXAMPLES.resolve("power-integral/target/packages");
    var run = "op-run";
    var nodes = plan.nodes().stream().sorted(Comparator.comparing(n -> n.resolved().packageDigest().value())).toList();
    for (var node : nodes) {
      var archive = switch (node.resolved().operatorType()) {
        case "gewu.industrial.power-reading" -> "gewu-power-reading-1.0.0.zip";
        case "gewu.industrial.power-integral" -> "gewu-power-integral-1.0.0.zip";
        default -> throw new AssertionError();
      };
      catalog.published(new Binding(run + "-" + catalog.bindings.size(), node.resolved().packageDigest().value(),
          node.catalogGeneration().value(), node.validationAttempt().value()), zips.resolve(archive));
    }
    var command = new Command("prepare", "worker", "session", row.spaceId(), run, run, row.graphId(),
        row.graphRevision(), WorkerPreparation.fingerprint(row.graphId(), row.graphRevision(), row.payloadDigest()),
        row.payloadDigest(), row.payload(), catalog.bindings);
    var host = new IdentityProof(command.workerId(), command.sessionId(), LocalSdkBinding.fingerprint(root).value());
    var server = catalog.serve(command, host.sdkDigest(), () -> false);
    try (var ledger = new PreparationLedger(host, 1)) {
      var client = new PackageMaterialClient("http://127.0.0.1:" + server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10));
      var loader = new PassiveOperatorLoader(root, client, null, host.sdkDigest());
      ledger.prepare(command.commandId(), command.sessionId(), run, command.digest(), () -> loader.open(command));
      var units = ledger.prepareUnits(command);
      var events = new RuntimeSamplingSession(ledger, root, client,
          new RuntimeSamplingSession.Limits(3, 2000000, 512, 100000), caps, mock(RuntimeAccess.Control.class)).events();
      var key = new EventChannel.Key(host, command);
      var request = new PowerChannel.Reserve(host, command, id("V" + row.graphRevision()), events.powerFormat(key),
          compiled.fingerprint(), compiled.partitions().digest(), compiled.partitions().payload(), proofs,
          ref, snapshot, target, capacity);
      var prepared = events.reserve(request);
      assertEquals(prepared, events.powerOrigins(key));
      Files.write(Path.of("target/power-units.json"), EventStateCodec.bytes(units));
      Files.write(Path.of("target/power-reserve.json"), EventStateCodec.bytes(request));
      Files.write(Path.of("target/power-prepared.json"), EventStateCodec.bytes(prepared));
    } finally {
      server.stop(0);
    }
  }
}
