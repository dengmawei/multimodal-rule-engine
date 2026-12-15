package io.gewu.platform.control.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.ListValue;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.Quality;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.StageExchange.Delivery;
import io.gewu.platform.control.domain.StageExchange.Lane;
import io.gewu.platform.control.domain.StageExchange.TerminalPublication;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.ExecutionPlan.ExchangeSpec;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import io.gewu.platform.plan.FixedStageRelation;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BoundedStageExchangeTest {
  @Test
  void stageDataCanSettleBeforeAnyWatermarkHasBeenPublished() {
    var unstarted = Lane.initial("op", "edge");
    var data = new Lane("op", "edge", 1, 1, null, null);
    var event = new EventRecord(new Identity("first-event"), new OutputRecord("reading", new TextValue("D1"),
        new TimestampValue(1, 0), new ObjectValue(Map.of()), new Quality(Set.of("GOOD"), null, List.of()),
        new RecordChange.Append()), Map.of());
    var position = new LanePosition(new Identity("edge"), 1, 1, new Identity("edge"), 1);
    var input = new Input(Kind.DATA, position, event.eventId(), null, new AppendEventJsonCodec().encode(event));
    var delivery = new MyBatisStageExchange.Settlement(unstarted, data, input, null);
    var proof = new MyBatisTimeExecution.DeliveryProof(null, delivery);

    assertFalse(proof.finalInput());
    assertNull(proof.previousWatermark());
    assertNull(proof.target());
    assertEquals(1, proof.progress().settled());
  }

  @Test
  void terminalIsRecoverableAfterReopeningExchangeAndNeverAdvancesOrdinaryWatermark() {
    var run = new RunStart.Row("op", "tenant", "org", "space", "actor", "service", "req", "task", "graph", "1",
        null, "run", "scope", RunStart.Phase.PREPARED, null, null, null, null);
    var edge = mock(ExchangeSpec.class);
    when(edge.exchangeId()).thenReturn(new Identity("edge"));
    var store = mock(StageExchangeMapper.class);
    var lane = new AtomicReference<>(new Lane("op", "edge", 0, 0, 60_000L, 60_000L));
    var end = new AtomicReference<TerminalPublication>();
    var delivery = new AtomicReference<Delivery>();
    when(store.lane("op", "edge")).thenAnswer(ignored -> lane.get());
    when(store.edgeDeliveries("op", "edge")).thenReturn(List.of());
    when(store.terminalForExchange("op", "edge")).thenAnswer(ignored -> end.get());
    when(store.at("op", "edge", 1)).thenAnswer(ignored -> delivery.get());
    when(store.byId(eq("op"), anyString())).thenAnswer(invocation -> {
      var stored = delivery.get();
      return stored != null && stored.deliveryId().equals(invocation.getArgument(1)) ? stored : null;
    });
    when(store.insertTerminalPublication(any())).thenAnswer(invocation -> { end.set(invocation.getArgument(0)); return 1; });
    when(store.insertDelivery(any())).thenAnswer(invocation -> { delivery.set(invocation.getArgument(0)); return 1; });
    when(store.updateLane(any(), any())).thenAnswer(invocation -> { lane.set(invocation.getArgument(1)); return 1; });

    var exchange = new MyBatisStageExchange(store, 5);
    var stage = new Identity("producer");
    String evidence = PackageDigest.ofBytes("frame".getBytes(StandardCharsets.UTF_8)).value();
    exchange.end(run, stage, edge, evidence, "source-end", new TimestampValue(59, 0), new TimestampValue(60, 1_000_000), 2);

    var restarted = new MyBatisStageExchange(store, 5);
    var head = restarted.head(run, edge);
    assertEquals(Kind.INPUT_END, head.input().kind());
    assertNull(head.input().watermark());
    assertEquals(59_000, head.terminal().analysisEndMillis());
    assertEquals(60_001, head.terminal().targetMillis());
    assertEquals(60_000L, head.after().settledWatermark());
    restarted.requireReplay(run, head.input());
    restarted.end(run, stage, edge, evidence, "source-end", new TimestampValue(59, 0), new TimestampValue(60, 1_000_000), 2);
    var proof = end.get();
    end.set(new TerminalPublication(proof.operationId(), proof.stageId(), proof.exchangeId(), proof.causeId(),
        proof.evidenceDigest(), proof.deliveryId(), proof.analysisEndMillis(), proof.publicationMillis(),
        proof.targetMillis() + 1, proof.acknowledgedUnits()));
    assertEquals("STAGE_EXCHANGE_END_MATERIAL_MISMATCH", assertThrows(RunStartException.class,
        () -> restarted.requireReplay(run, head.input())).code());
    end.set(proof);
    assertEquals("STAGE_EXCHANGE_END_CONFLICT", assertThrows(RunStartException.class,
        () -> restarted.end(run, stage, edge, evidence, "other-end", new TimestampValue(59, 0),
            new TimestampValue(60, 1_000_000), 2)).code());
    assertEquals("STAGE_EXCHANGE_ALREADY_ENDED", assertThrows(RunStartException.class,
        () -> restarted.watermark(run, edge, evidence, "later-W", new TimestampValue(61, 0), true)).code());
    restarted.settle(head);
    assertNull(restarted.head(run, edge));
    verify(store, times(1)).insertDelivery(any());
    verify(store, times(1)).insertTerminalPublication(any());
  }

  @Test
  void meterMayUseTheRightBoundarySampleWhileGridAndPointExcludeIt() {
    var range = new InputProgress.RangeRow("op", 10, 40);
    var meter = NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1;
    var grid = NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1;
    assertFalse(InputProgress.outsideAnalysisRange(meter, "meterReading", range, 40));
    assertTrue(InputProgress.outsideAnalysisRange(meter, "meterReading", range, 41));
    assertTrue(InputProgress.outsideAnalysisRange(meter, "meterReading", range, 9));
    assertTrue(InputProgress.outsideAnalysisRange(meter, "equipmentStatus", range, 40));
    assertTrue(InputProgress.outsideAnalysisRange(grid, "measurement", range, 40));
    assertFalse(InputProgress.outsideAnalysisRange(grid, "measurement", range, 39));
    assertTrue(InputProgress.outsideAnalysisRange(NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, "sample", range, 40));
  }

  @Test
  void fixedKeysIncludeTheUnreportedDeviceAndItsGroupWithoutReadingData() {
    var definition = new ObjectValue(Map.of("groups", new ObjectValue(Map.of("G1",
        new ListValue(List.of(new TextValue("D2"), new TextValue("D1")))))));
    var roster = new ResourceSnapshot(new Identity("roster"), ResourceSnapshot.Kind.RELATION,
        FixedStageRelation.contentDigest(definition), definition, Set.of("read"));

    assertEquals(List.of(new TextValue("D1"), new TextValue("D2")), FixedTimeUnitKeys.members(roster, "device"));
    assertEquals(List.of(new TextValue("G1")), FixedTimeUnitKeys.members(roster, "group"));
    assertThrows(RunStartException.class, () -> FixedTimeUnitKeys.members(roster, "unbound"));
  }
}
