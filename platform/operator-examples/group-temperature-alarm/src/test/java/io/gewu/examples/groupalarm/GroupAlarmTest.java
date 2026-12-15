package io.gewu.examples.groupalarm;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GroupAlarmTest {
  private static final ConfigView CONFIG = new ConfigView(new ObjectValue(Map.of()));
  private static final PackageDigest DIGEST = new PackageDigest("sha256:" + "c".repeat(64));
  private static final Identity RELATION = new Identity("rel-a");
  private static final Identity PROFILE = new Identity("stage-exchange-event-time-ms-v1");
  private static final Map<Identity, ResourceSnapshot> RESOURCES = Map.of(RELATION,
      new ResourceSnapshot(RELATION, ResourceSnapshot.Kind.RELATION, DIGEST,
          new ObjectValue(Map.of("groups", new ObjectValue(Map.of("G1",
              new ListValue(List.of(new TextValue("D1"), new TextValue("D2"))))))), Set.of("read")));

  @Test
  void eightIndependentNodesResolveTheirPortAndStateContracts() {
    var chain = List.of("TemperatureSource", "QualityGate", "UnitConvert", "Relation",
        "LatestAssociation", "Condition", "AlarmLifecycle", "AlarmCapture");
    var names = List.of("temperature-source", "temperature-quality-gate", "temperature-unit-convert",
        "temperature-relation", "latest-temperature-association", "temperature-condition",
        "temperature-alarm-lifecycle", "temperature-alarm-capture");
    EventContract previous = null;
    for (int i = 0; i < chain.size(); i++) {
      var stage = open(chain.get(i), names.get(i), RESOURCES, previous);
      var node = stage.node;
      assertEquals(PROFILE, node.requirements().time().profile());
      assertEquals(i == 3 || i == 4 ? Map.of(RELATION, DIGEST) : Map.of(), node.fixedDependencies());
      assertEquals(i == 4 || i == 6, !node.stateDescriptors().isEmpty());
      assertEquals(i == 5 || i == 6, node.requirements().time().completeChangesRequired());
      if (i == 1) assertTrue(node.outputContracts().containsKey("quality-error"));
      if (i == 3) assertTrue(node.outputContracts().containsKey("relation-error"));
      previous = node.outputContracts().get("out");
    }
    assertNull(previous);
    assertThrows(IllegalArgumentException.class, () -> open("Relation", "temperature-relation", Map.of(), null));
  }

  @Test
  void normalTimelineHasCompleteRevisionsAndEqualBusinessIdentityAcrossBatching() {
    var batch = new Chain();
    batch.good(0, "363.15", "361.15");
    batch.good(70_000, "353.15", "355.15");
    assertTrue(batch.alarms.isEmpty());
    batch.watermark(200_000);
    assertEquals(List.of("TRIGGERED@60000", "RECOVERED@70000"), transitions(batch.alarms));
    assertEquals(List.of("TRUE@0", "FALSE@70000"), states(batch.conditions));
    assertEquals(0, new BigDecimal("89.00").compareTo(decimal(batch.conditions.get(0), "meanTemperature")));
    assertEquals(0, new BigDecimal("81.00").compareTo(decimal(batch.conditions.get(1), "meanTemperature")));
    assertEquals(List.of("1", "2"), batch.conditions.stream()
        .map(record -> ((RecordChange.Upsert) record.change()).revision().value()).toList());
    assertEquals("G1", ((RecordChange.Upsert) batch.conditions.get(0).change()).resultKey().value());
    assertEquals(text(batch.alarms.get(0), "episodeId"), text(batch.alarms.get(1), "episodeId"));

    var split = new Chain();
    split.good(0, "363.15", "361.15");
    split.watermark(60_001);
    split.good(70_000, "353.15", "355.15");
    split.watermark(200_000);
    assertEquals(batch.alarms, split.alarms);
    assertEquals(batch.conditions, split.conditions);

    var outOfOrder = new Chain();
    outOfOrder.good(70_000, "353.15", "355.15");
    outOfOrder.good(0, "363.15", "361.15");
    outOfOrder.watermark(200_000);
    assertEquals(batch.alarms, outOfOrder.alarms);
    assertEquals(batch.conditions, outOfOrder.conditions);
  }

  @Test
  void expiryKeepsOneEpisodeUntilCompleteEffectiveFalseAfterRecreation() {
    var chain = new Chain();
    chain.good(0, "363.15", "361.15");
    chain.sample("D1", 90_000, "330.15", "BAD", "bad-active-temperature");
    chain.watermark(200_000);
    assertEquals(List.of("TRUE@0", "UNKNOWN@150000"), states(chain.conditions));
    assertEquals(List.of("TRIGGERED@60000"), transitions(chain.alarms));
    assertEquals(List.of("BAD_QUALITY"), chain.errors.stream().map(error -> text(error, "reason")).toList());
    chain.restart();
    chain.sample("D1", 210_000, "363.15", "GOOD", "partial");
    chain.watermark(210_001);
    assertEquals("UNKNOWN@210000", states(chain.conditions).get(2));
    assertThrows(IllegalArgumentException.class, () -> chain.sample("D2", 100_000, "353.15", "GOOD", "late"));
    chain.sample("D2", 211_000, "361.15", "GOOD", "other");
    chain.watermark(211_001);
    assertEquals("TRUE@211000", states(chain.conditions).get(3));
    assertEquals(List.of("TRIGGERED@60000"), transitions(chain.alarms));
    chain.good(220_000, "353.15", "355.15");
    chain.watermark(221_000);
    assertEquals(List.of("TRIGGERED@60000", "RECOVERED@220000"), transitions(chain.alarms));
    assertEquals(text(chain.alarms.get(0), "episodeId"), text(chain.alarms.get(1), "episodeId"));
  }

  @Test
  void equalToThresholdRemainsFalse() {
    var chain = new Chain();
    chain.good(0, "358.15", "358.15");
    chain.watermark(140_000);
    assertEquals(List.of("FALSE@0"), states(chain.conditions));
    assertTrue(chain.alarms.isEmpty());
  }

  @Test
  void missingIntervalBreaksAnUntriggeredCandidate() {
    var chain = new Chain();
    chain.sample("D2", -120_000, "361.15", "GOOD", "old-D2");
    chain.sample("D1", 0, "363.15", "GOOD", "initial-D1");
    chain.good(40_000, "363.15", "361.15");
    chain.watermark(140_000);
    assertEquals(List.of("UNKNOWN@-120000", "TRUE@0", "UNKNOWN@30000", "TRUE@40000"), states(chain.conditions));
    assertEquals(List.of("TRIGGERED@100000"), transitions(chain.alarms));
  }

  @Test
  void exactDeadlineTriggersBeforeFalseAndFortySecondsDoesNotTrigger() {
    var early = new Chain();
    early.good(0, "363.15", "361.15");
    early.good(40_000, "353.15", "355.15");
    early.watermark(200_000);
    assertTrue(early.alarms.isEmpty());

    var exact = new Chain();
    exact.good(0, "363.15", "361.15");
    exact.watermark(60_000);
    assertTrue(exact.alarms.isEmpty());
    exact.good(60_000, "353.15", "355.15");
    exact.watermark(60_001);
    assertEquals(List.of("TRIGGERED@60000", "RECOVERED@60000"), transitions(exact.alarms));
  }

  @Test
  void expiryAtWatermarkWaitsForSameTimeReplacementAndUsesFixedSampleTieBreak() {
    var chain = new Chain();
    chain.good(0, "363.15", "361.15");
    chain.watermark(150_000);
    assertEquals(List.of("TRUE@0"), states(chain.conditions));
    chain.sample("D1", 150_000, "363.15", "GOOD", "rank-z");
    chain.sample("D1", 150_000, "300.00", "GOOD", "rank-a");
    chain.sample("D2", 150_000, "361.15", "GOOD", "rank-b");
    chain.watermark(150_001);
    assertEquals(List.of("TRUE@0", "TRUE@150000"), states(chain.conditions));
    assertEquals(List.of("TRIGGERED@60000"), transitions(chain.alarms));
  }

  @Test
  void badAndMissingMembersDoNotInventFalseOrUseTheRemainingDeviceAlone() {
    var chain = new Chain();
    chain.sample("D1", 0, "363.15", "GOOD", "hot");
    chain.sample("D2", 1_000, null, "BAD", "bad-temperature");
    chain.sample("D3", 2_000, "370.00", "GOOD", "unbound-device");
    chain.watermark(200_000);
    assertEquals(List.of("UNKNOWN@0", "UNKNOWN@150000"), states(chain.conditions));
    var members = (ListValue) chain.conditions.get(0).payload().values().get("members");
    assertEquals("D2", ((TextValue) ((ObjectValue) members.values().get(1)).values().get("deviceId")).value());
    assertEquals("MISSING", ((TextValue) ((ObjectValue) members.values().get(1)).values().get("status")).value());
    assertEquals(List.of("BAD_QUALITY", "DEVICE_NOT_IN_RELATION"),
        chain.errors.stream().map(error -> text(error, "reason")).toList());
    assertTrue(chain.alarms.isEmpty());
  }

  private static List<String> states(List<OutputRecord> records) {
    return records.stream().map(record -> text(record, "condition") + "@" + record.eventTime().instant().toEpochMilli()).toList();
  }

  private static List<String> transitions(List<OutputRecord> records) {
    return records.stream().map(record -> text(record, "transition") + "@" + record.eventTime().instant().toEpochMilli()).toList();
  }

  private static BigDecimal decimal(OutputRecord record, String name) {
    return ((DecimalValue) record.payload().values().get(name)).value();
  }

  private static String text(OutputRecord record, String name) {
    return ((TextValue) record.payload().values().get(name)).value();
  }

  private static TimestampValue time(long millis) {
    var time = Instant.ofEpochMilli(millis);
    return new TimestampValue(time.getEpochSecond(), time.getNano());
  }

  private static RuntimeStage open(
      String className, String name, Map<Identity, ResourceSnapshot> resources, EventContract input) {
    String type = "gewu.industrial." + name;
    var node = new Identity(name);
    var binding = new ResolveContext.Binding(DIGEST, type, DIGEST);
    var inputs = new InputContracts(input == null ? Map.of() : Map.of("in",
        List.of(new InputContracts.Binding(new Identity("edge"), new Identity("upstream"), "out", input))));
    try {
      var prefix = "io.gewu.examples.groupalarm." + className;
      var planner = (OperatorPlanner) Class.forName(prefix + "$Planner").getConstructor().newInstance();
      var factory = (OperatorFactory) Class.forName(prefix + "$Factory").getConstructor().newInstance();
      assertTrue(planner.validateConfig(CONFIG).diagnostics().isEmpty());
      return new RuntimeStage(factory, planner.resolve(
          new ResolveContext(node, new Revision("1"), resources, Set.of(), binding), CONFIG, inputs), resources);
    } catch (ReflectiveOperationException unavailable) {
      return fail("Stage declaration missing for " + type, unavailable);
    }
  }

  private static final class Chain {
    final RuntimeStage gate = open("QualityGate", "temperature-quality-gate", RESOURCES, null);
    final RuntimeStage convert = open("UnitConvert", "temperature-unit-convert", RESOURCES, null);
    final RuntimeStage relation = open("Relation", "temperature-relation", RESOURCES, null);
    final RuntimeStage associate = open("LatestAssociation", "latest-temperature-association", RESOURCES, null);
    final RuntimeStage condition = open("Condition", "temperature-condition", RESOURCES, null);
    final RuntimeStage alarm = open("AlarmLifecycle", "temperature-alarm-lifecycle", RESOURCES, null);
    final List<OutputRecord> errors = new ArrayList<>();
    final List<OutputRecord> conditions = new ArrayList<>();
    final List<OutputRecord> alarms = new ArrayList<>();

    void good(long at, String d1, String d2) {
      sample("D1", at, d1, "GOOD", "D1-" + at);
      sample("D2", at, d2, "GOOD", "D2-" + at);
    }

    void sample(String device, long at, String kelvin, String quality, String id) {
      var event = new OutputRecord("measurement", new TextValue(device), time(at),
          new ObjectValue(Map.of("value", kelvin == null ? NullValue.INSTANCE : new DecimalValue(new BigDecimal(kelvin)))),
          new Quality(Set.of(quality), null, List.of()), new RecordChange.Append());
      gate.event(id, event, (port, checked) -> {
        if ("quality-error".equals(port)) errors.add(checked);
        else convert.event(id, checked, (convertedPort, converted) ->
            relation.event(id, converted, (relationPort, related) -> {
              if ("relation-error".equals(relationPort)) errors.add(related);
              else associate.event(id, related, (ignored, unexpected) -> fail("A raw sample published before W"));
            }));
      });
    }

    void watermark(long at) {
      associate.watermark(at, (port, related) -> {
        String id = "association-" + ((RecordChange.Upsert) related.change()).revision().value();
        condition.event(id, related, (conditionPort, decided) -> {
          conditions.add(decided);
          alarm.event(id, decided, (alarmPort, unexpected) -> fail("Alarm published outside timer"));
        });
      });
      alarm.watermark(at, (port, record) -> alarms.add(record));
    }

    void restart() {
      associate.restart();
      alarm.restart();
    }
  }

  /** 业务规则夹具保留 SDK 的值和定时器。控制/Worker 的持久事务和接管需要独立联验。 */
  private static final class RuntimeStage implements OperatorContext {
    private final OperatorFactory factory;
    private final ResolvedNode node;
    private final Map<Identity, ResourceSnapshot> resources;
    private final Map<StateCell, PublicValue> stateCells = new HashMap<>();
    private final Map<Identity, TimerEvent> timers = new HashMap<>();
    private final Map<Identity, Long> generations = new HashMap<>();
    private TimestampValue published;
    private PublicValue currentKey;
    private Kind kind;
    private Operator operator;

    RuntimeStage(OperatorFactory factory, ResolvedNode node, Map<Identity, ResourceSnapshot> resources) {
      this.factory = factory;
      this.node = node;
      this.resources = resources;
      restart();
    }

    void restart() {
      if (operator != null) operator.close();
      operator = factory.create(node, this);
      operator.open();
    }

    void event(String id, OutputRecord value, OutputCollector output) {
      currentKey = value.entityKey();
      kind = Kind.EVENT;
      operator.onEvent(new InputEvent("in", new EventRecord(new Identity(id), value, Map.of())), output);
    }

    void watermark(long at, OutputCollector output) {
      currentKey = new TextValue("G1");
      if (operator instanceof WatermarkAware aware) {
        kind = Kind.WATERMARK;
        aware.onWatermark(new WatermarkEvent(PROFILE, time(at), false, null, null), output);
      }
      if (operator instanceof TimerAware timerAware) {
        int callbacks = 0;
        while (true) {
          var first = timers.values().stream().filter(timer -> !timer.dueTime().instant().isAfter(time(at).instant()))
              .min(Comparator.comparing(timer -> timer.dueTime().instant())).orElse(null);
          if (first == null) break;
          assertTrue(++callbacks <= 200, "Repeated due timer");
          timers.remove(first.timerName());
          kind = Kind.TIMER;
          timerAware.onTimer(first, output);
        }
      }
      published = time(at);
    }

    @Override public Identity nodeId() { return node.nodeId(); }
    @Override public Identity runScope() { return new Identity("scope"); }
    @Override public PackageDigest packageDigest() { return DIGEST; }
    @Override public ConfigView config() { return CONFIG; }
    @Override public Map<Identity, ResourceSnapshot> resources() { return resources; }
    @Override public void diagnose(Diagnostic diagnostic) { fail(diagnostic.toString()); }

    @Override public CallbackView current() {
      return new CallbackView() {
        @Override public PublicValue businessKey() { return currentKey; }
        @Override public Identity keyDomain() { return node.requirements().partition().keyDomain(); }
        @Override public Kind kind() { return kind; }
        @Override public TimestampValue processingTime() { return time(0); }
        @Override public TimestampValue watermark() { return published; }
      };
    }

    @Override public TimerAccess timers() {
      return new TimerAccess() {
        @Override public void cancel(Identity name) { timers.remove(name); }
        @Override public void register(Identity name, TimestampValue due, PublicValue payload) {
          var prior = timers.get(name);
          if (prior != null && prior.dueTime().equals(due) && Objects.equals(prior.payload(), payload)) return;
          long generation = generations.merge(name, 1L, Long::sum);
          timers.put(name, new TimerEvent(name, due, generation, 1, payload));
        }
      };
    }

    @Override public StateAccess state() {
      return new StateAccess() {
        @Override public ValueState value(StateDescriptor descriptor) {
          assertTrue(node.stateDescriptors().contains(descriptor));
          return handle(descriptor, null);
        }
        @Override public MapState map(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
        @Override public ListState list(StateDescriptor descriptor) { throw new UnsupportedOperationException(); }
      };
    }

    private StateAccess.ValueState handle(StateDescriptor descriptor, PublicValue namespace) {
      return new StateAccess.ValueState() {
        private StateCell cell() { return new StateCell(currentKey, descriptor.stateName(), namespace); }
        @Override public FieldValue read() {
          var value = stateCells.get(cell());
          return value == null ? FieldValue.missing() : FieldValue.of(value);
        }
        @Override public void update(PublicValue value) { stateCells.put(cell(), value); }
        @Override public void clear() { stateCells.remove(cell()); }
        @Override public StateAccess.ValueState inNamespace(PublicValue value) {
          assertNotNull(descriptor.namespaceSchema());
          return handle(descriptor, value);
        }
      };
    }

    private record StateCell(PublicValue key, String stateName, PublicValue namespace) {}
  }
}
