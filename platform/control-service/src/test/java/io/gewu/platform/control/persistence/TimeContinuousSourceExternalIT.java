package io.gewu.platform.control.persistence;

import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.domain.InputProgress.ContinuousPolicy;
import io.gewu.platform.control.domain.InputProgress.Dependency;
import io.gewu.platform.control.domain.InputProgress.Partition;
import io.gewu.platform.control.domain.InputProgress.RegistrationRequest;
import io.gewu.platform.control.domain.InputProgress.Request;
import io.gewu.platform.control.domain.KafkaIngress;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStart.Command;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart.Spec;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.NodeSpec;
import io.gewu.platform.plan.ExecutionPlan.Role;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.sdk.ResolvedNode;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static io.gewu.platform.contracts.ManifestCapabilityRegistry.CONTINUOUS_POINT_INPUT_V1;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/** 真实 MyBatis 和事务库，验证受控来源材料。Worker、外部引用和换主证明由完整验收链另核。 */
class TimeContinuousSourceExternalIT {
  @Test @Timeout(60)
  void kafkaKeyBudgetIsFixedPerRegistrationAndLegacyUsesTheDefault() throws Exception {
    try (var database = open()) {
      for (String migration : List.of("V017__task_time_input.sql", "V020__task_time_analysis.sql",
          "V025__task_time_source_retention.sql", "V040__task_kafka_source_checkpoint.sql",
          "V041__task_kafka_source_key_budget.sql")) {
        TimeInputExternalIT.applyMigration(database, migration);
      }
      var store = TimeInputExternalIT.store(database, true);
      var restarted = TimeInputExternalIT.store(database, true);
      var source = new MyBatisTimeInput(TimeExecutionExternalIT.runtime(database).sessions().getMapper(TimeInputMapper.class));
      var plan = continuousPlan();
      var part = new KafkaIngress.Partition("cluster-a", "topic-a", "test-topic", 0);
      var policy = new ContinuousPolicy(16, 64);
      var revision = new Revision("1");
      var starts = List.of(new KafkaIngress.Start(part, 0));
      var standard = new KafkaIngress.Registration(revision, starts, null, policy);
      var expanded = new KafkaIngress.Registration(revision, starts, null, policy, 129);

      assertThrows(IllegalArgumentException.class, () -> new KafkaIngress.Registration(revision, starts, null, null, 129));
      assertThrows(IllegalArgumentException.class, () -> new KafkaIngress.Registration(revision, starts, null, policy, 10_001));

      var actor = TimeInputExternalIT.actor("kafka-key-policy-" + UUID.randomUUID());
      for (var registration : List.of(standard, expanded)) {
        String identity = "kafka-keys-" + registration.maxSourceKeys();
        var command = new Command(identity, identity, "continuous-graph", "1", plan.planFingerprint().value());
        var run = store.fix(actor, store.accept(actor, command), Spec.from(command, ExecutionPlanCodec.freeze(plan)));
        var original = store.registerKafkaIngress(actor, run, registration);
        assertEquals(original, restarted.registerKafkaIngress(actor, run, registration));
        var changed = registration == expanded ? standard : expanded;
        assertEquals("TIME_INPUT_SOURCE_KEY_LIMIT_ALREADY_FIXED", assertThrows(RunStartException.class,
            () -> restarted.registerKafkaIngress(actor, run, changed)).code());
        assertEquals(original, restarted.readKafkaIngress(actor, run));
        assertEquals(registration.maxSourceKeys(), source.retention(run).maxKeys());
      }
    }
  }

  @Test @Timeout(240)
  void retainedSegmentsCrossPosition256AndReplaysRemainAvailableAtFullQuota() throws Exception {
    try (var database = open()) {
      var fixture = fixture(database, new ContinuousPolicy(256, 258));
      for (long sequence = 1; sequence <= 258; sequence++) {
        var receipt = fixture.append(watermark(fixture.lane(), sequence));
        assertEquals(sequence, receipt.sourcePosition());
      }

      var source = new MyBatisTimeInput(TimeExecutionExternalIT.runtime(database).sessions().getMapper(TimeInputMapper.class));
      var reopened = TimeExecutionExternalIT.runtime(database).store(false);
      var secondSegment = source.replay(fixture.run(), fixture.actor(), fixture.lane().laneId(), 2, 0, 1);
      assertEquals(watermark(fixture.lane(), 257), secondSegment.records().get(0).request());
      assertEquals(257L, secondSegment.nextAfterPosition());
      assertEquals(watermark(fixture.lane(), 258),
          source.replay(fixture.run(), fixture.actor(), fixture.lane().laneId(), 2, 257, 1).records().get(0).request());
      assertEquals(List.of(1L, 2L), source.segments(fixture.run(), fixture.actor(), fixture.lane().laneId(), 0, 8)
          .segments().stream().map(segment -> segment.segment()).toList());
      var receipt = reopened.readTimeInputReceipt(fixture.actor(), fixture.run(), watermark(fixture.lane(), 258)
          .input().deliveryId().value());
      assertEquals(receipt, reopened.admitTimeInput(fixture.actor(), fixture.run(), watermark(fixture.lane(), 258)));
      assertTrue(source.retention(fixture.run()).backpressured());
      assertEquals("TIME_INPUT_LANE_GAP", assertThrows(RunStartException.class,
          () -> fixture.append(watermark(fixture.lane(), 260))).code());
      assertEquals(429, assertThrows(RunStartException.class, () -> fixture.append(watermark(fixture.lane(), 259))).status());
      assertEquals(258, source.retention(fixture.run()).retained());
      System.out.printf("TIME_INPUT_CONTINUOUS_BOUNDARY operation=%s scope=%s retained=258 next=259 digest=%s%n",
          fixture.run().operationId(), fixture.run().runScope(), receipt.digest());
    }
  }

  @Test @Timeout(120)
  void completeSourceSegmentReclaimsOnlyThroughProtectedFrontierAndReopensCapacity() throws Exception {
    try (var database = open()) {
      var fixture = fixture(database, new ContinuousPolicy(2, 3));
      var event = TimeInputExternalIT.data(fixture.lane(), 1, "first");
      fixture.append(event);
      fixture.append(watermark(fixture.lane(), 2));
      fixture.append(watermark(fixture.lane(), 3));
      var source = fixture.input();
      var run = fixture.run();
      assertTrue(source.retention(run).backpressured());
      assertEquals(1, source.retention(run).admittedKeys());
      assertEquals(400, assertThrows(RunStartException.class,
          () -> source.replay(run, fixture.actor(), fixture.lane().laneId(), 0, 0, 5)).status());
      assertEquals(400, assertThrows(RunStartException.class,
          () -> source.segments(run, fixture.actor(), fixture.lane().laneId(), 0, 65)).status());
      assertEquals("TIME_INPUT_SEGMENT_RETAINED", assertThrows(RunStartException.class,
          () -> fixture.txValue(() -> source.reclaim(run, fixture.lane().laneId(), 1, 2))).code());

      fixture.txValue(() -> {
        source.discard(source.previewSettlement(run, fixture.lane().laneId(), event.input().deliveryId().value()), "BAD_QUALITY");
        source.applySettlement(source.previewSettlement(run, fixture.lane().laneId(), watermark(fixture.lane(), 2)
            .input().deliveryId().value()));
        return true;
      });
      assertEquals("TIME_INPUT_SEGMENT_RETAINED", assertThrows(RunStartException.class,
          () -> fixture.txValue(() -> source.reclaim(run, fixture.lane().laneId(), 1, 1))).code());
      assertEquals(2L, fixture.txValue(() -> source.reclaim(run, fixture.lane().laneId(), 1, 2)));
      assertEquals(2L, fixture.txValue(() -> source.reclaim(run, fixture.lane().laneId(), 1, 2)));
      var retention = source.retention(run);
      assertEquals(1L, retention.retained());
      assertEquals(1L, retention.pending());
      assertFalse(retention.backpressured());
      assertEquals(1L, source.continuousDiscardCounts(run).get(0).count());
      assertEquals(410, assertThrows(RunStartException.class, () -> fixture.append(event)).status());
      assertEquals(410, assertThrows(RunStartException.class,
          () -> source.replay(run, fixture.actor(), fixture.lane().laneId(), 1, 0, 5)).status());
      assertEquals(404, assertThrows(RunStartException.class,
          () -> fixture.store().readTimeInputReceipt(fixture.actor(), run, event.input().deliveryId().value())).status());
      assertEquals(4L, fixture.append(watermark(fixture.lane(), 4)).sourcePosition());
      assertNotNull(source.recoveryBasis(run, Map.of(), Map.of(fixture.lane().laneId(), 2L)));
      System.out.printf("TIME_INPUT_CONTINUOUS_RECLAIM operation=%s scope=%s released=2 retained=2 next=5%n",
          run.operationId(), run.runScope());
    }
  }

  private static com.zaxxer.hikari.HikariDataSource open() throws Exception {
    return ControlPersistence.dataSource(TimeInputExternalIT.configuration(Path.of(System.getProperty("t02.connections"))));
  }

  @Test @Timeout(60)
  void segmentSealBoundsReclaimAndLegacyStillChecksTheTail() throws Exception {
    try (var database = open()) {
      for (String mode : List.of("sealed", "legacy", "wrong-seal", "wrong-current-prefix")) {
        var fixture = fixture(database, new ContinuousPolicy(2, 4));
        var run = fixture.run();
        String operation = run.operationId();
        String lane = fixture.lane().laneId();
        long admitted = mode.equals("wrong-current-prefix") ? 2 : 3;
        for (long position = 1; position <= admitted; position++) {
          fixture.append(watermark(fixture.lane(), position));
        }
        fixture.txValue(() -> {
          for (long position = 1; position <= 2; position++) {
            String delivery = watermark(fixture.lane(), position).input().deliveryId().value();
            fixture.input().applySettlement(fixture.input().previewSettlement(run, lane, delivery));
          }
          return true;
        });
        var original = fixture.runtime().sessions().getMapper(TimeInputMapper.class);
        assertNotNull(original.sourceSegmentSeal(operation, lane, 2));
        assertNull(original.sourceSegmentSeal(operation, lane, 3));

        var reads = mock(TimeInputMapper.class, delegatesTo(original));
        var source = new MyBatisTimeInput(reads);
        if (mode.equals("wrong-seal") || mode.equals("wrong-current-prefix")) {
          String corruptedDigest = "sha256:" + "0".repeat(64);
          if (mode.equals("wrong-seal")) {
            doReturn(corruptedDigest).when(reads).sourceSegmentSeal(operation, lane, 2);
          } else {
            var journal = original.retentionLanes(operation).get(0);
            assertEquals(1, fixture.txValue(() -> original.advanceAdmittedPrefix(journal, corruptedDigest)));
          }
          assertEquals("TIME_RECOVERY_INPUT_PREFIX_MISMATCH", assertThrows(RunStartException.class,
              () -> fixture.txValue(() -> source.reclaim(run, lane, 1, 2))).code());
          assertEquals(0, original.retentionLanes(operation).get(0).releasedThrough());
          assertNotNull(original.materialAt(operation, lane, 2));
          continue;
        }
        if (mode.equals("legacy")) {
          fixture.txValue(() -> original.deleteSourceSegmentSealsThrough(operation, lane, 2));
        }

        // 后继位置不可读时，新段只核对当前释放范围，旧段仍须用完整链证明有效。
        doReturn(List.of()).when(reads).sourceSegment(eq(operation), eq(lane), anyLong(), eq(3L), anyInt());
        if (mode.equals("legacy")) {
          assertEquals("TIME_RECOVERY_INPUT_MISSING", assertThrows(RunStartException.class,
              () -> fixture.txValue(() -> source.reclaim(run, lane, 1, 2))).code());
          assertEquals(0, original.retentionLanes(operation).get(0).releasedThrough());
          assertEquals(2L, fixture.txValue(() -> fixture.input().reclaim(run, lane, 1, 2)));
        } else {
          assertEquals(2L, fixture.txValue(() -> source.reclaim(run, lane, 1, 2)));
        }
        assertNull(original.sourceSegmentSeal(operation, lane, 2));
        assertNotNull(original.materialAt(operation, lane, 3));
        assertEquals("TIME_RECOVERY_INPUT_MISSING", assertThrows(RunStartException.class,
            () -> source.recoveryBasis(run, Map.of(), Map.of(lane, 2L))).code());
        assertNotNull(fixture.input().recoveryBasis(run, Map.of(), Map.of(lane, 2L)));
      }
    }
  }

  private static Request watermark(Dependency lane, long position) {
    return InputProgressTest.input(lane, position, Kind.WATERMARK, 60 * position);
  }

  private static Fixture fixture(DataSource database, ContinuousPolicy policy) throws Exception {
    for (var sql : List.of("V017__task_time_input.sql", "V020__task_time_analysis.sql",
        "V025__task_time_source_retention.sql", "V043__task_time_source_segment_seal.sql")) {
      TimeInputExternalIT.applyMigration(database, sql);
    }
    var runtime = TimeExecutionExternalIT.runtime(database);
    var store = runtime.store(false);
    var source = new MyBatisTimeInput(runtime.sessions().getMapper(TimeInputMapper.class));
    var actor = TimeInputExternalIT.actor("continuous-source-" + UUID.randomUUID());
    var plan = continuousPlan();
    var start = new Command("continuous-source", "continuous-task", "continuous-graph", "1",
        plan.planFingerprint().value());
    var run = store.fix(actor, store.accept(actor, start), Spec.from(start, ExecutionPlanCodec.freeze(plan)));
    assertEquals("TIME_INPUT_CONTINUOUS_POLICY_REQUIRED_OR_UNEXPECTED", assertThrows(RunStartException.class,
        () -> store.registerTimeInput(actor, run, new RegistrationRequest(new Revision("1"), List.of(new Partition("p0", 1)))))
        .code());
    var registered = store.registerTimeInput(actor, run,
        new RegistrationRequest(new Revision("1"), List.of(new Partition("p0", 1)), null, policy));
    return new Fixture(run, actor, registered.lanes().get(0).dependency(), store, source, runtime);
  }

  static ExecutionPlan continuousPlan() throws Exception {
    var original = TimeExecutionExternalIT.plan(false);
    var nodes = original.nodes().stream().map(node -> {
      if (node.role() != Role.OPERATOR) return node;
      var before = node.resolved();
      var capabilities = new HashSet<>(before.requiredCapabilities());
      capabilities.add(CONTINUOUS_POINT_INPUT_V1);
      var resolved = new ResolvedNode(before.nodeId(), before.operatorType(), before.packageDigest(), before.canonicalConfig(),
          before.configFingerprint(), before.portShape(), before.outputContracts(), before.stateDescriptors(),
          before.requirements(), before.fixedDependencies(), capabilities, before.diagnostics());
      return new NodeSpec(resolved, node.catalogGeneration(), node.validationAttempt(),
          node.role(), node.connector(), node.resourceContextFingerprint());
    }).toList();
    return new ExecutionPlan(original.rules(), original.graphFingerprint(), original.planningInputFingerprint(),
        original.planFingerprint(), nodes, original.stages(), original.exchanges(), original.terminals());
  }

  private record Fixture(Row run, Actor actor, Dependency lane, MyBatisRunStartStore store, MyBatisTimeInput input,
      TimeExecutionExternalIT.RuntimeFixture runtime) {
    io.gewu.platform.control.domain.InputProgress.Receipt append(Request request) {
      return store.admitTimeInput(actor, run, request);
    }

    <T> T txValue(java.util.function.Supplier<T> operation) {
      return runtime.transactions().execute(status -> {
        runtime.runMapper().lock(actor, run.requestId());
        return operation.get();
      });
    }
  }
}
