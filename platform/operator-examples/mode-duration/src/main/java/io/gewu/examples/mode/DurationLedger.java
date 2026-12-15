package io.gewu.examples.mode;

import static io.gewu.examples.mode.ModeContracts.required;
import static io.gewu.platform.contracts.ValueType.Primitive.INT64;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.IntervalCoverageContract.Mode;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.Int64Value;
import io.gewu.platform.contracts.PublicValue.ObjectValue;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.ValueType;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 将变化序列切成连续半开区间，已发送游标与输出同帧提交。 */
public final class DurationLedger {
  private static final String POSITION = "duration-ledger-position";
  private static final ValueType POSITION_TYPE = new ValueType.ObjectType(Map.of(
      "cursor", required(INT64), "mode", required(STRING), "coveredThrough", required(INT64)));

  private DurationLedger() {}

  public static final class Planner extends ModePlanner {
    public Planner() {
      super(ModeContracts.CHANGE, IntervalCoverageContract.modeContract(), ModeSettings.CALENDAR_FIELDS, false);
    }

    @Override List<StateDescriptor> states(Identity nodeId) {
      return List.of(state(nodeId, POSITION, POSITION_TYPE, null, 256));
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) {
      var settings = new ModeSettings(node.canonicalConfig());
      settings.calendar(context.resources());
      return new Ledger(node, context, settings.range(), settings.identity("coverageDomain"));
    }
  }

  private record Position(long cursor, Mode mode, long coveredThrough) {}

  private static final class Ledger extends ModeOperator.Managed implements WatermarkAware {
    private final ModeSettings.Range range;
    private final Identity domain;

    Ledger(ResolvedNode node, OperatorContext context, ModeSettings.Range range, Identity domain) {
      super(node, context);
      this.range = range;
      this.domain = domain;
    }

    @Override public void onEvent(InputEvent input, OutputCollector output) {
      var change = input.event();
      requireKey(change.entityKey());
      var before = position();
      long at = millis(change.eventTime());
      if (at < before.cursor() || at >= range.end()) throw new IllegalArgumentException("MODE_CHANGE_OUTSIDE_OPEN_RANGE");
      var next = Mode.valueOf(text(change.payload(), "mode"));
      if (next == before.mode()) throw new IllegalArgumentException("MODE_CHANGE_REDUNDANT");

      emit(before, at, at, output);
      save(new Position(at, next, before.coveredThrough()));
    }

    @Override public void onWatermark(WatermarkEvent event, OutputCollector output) {
      if (event.terminal() && millis(event.analysisEnd()) != range.end()) {
        throw new IllegalStateException("MODE_ANALYSIS_HORIZON_MISMATCH");
      }
      long publication = millis(event.terminal() ? event.publicationTime() : event.watermark());
      long through = event.terminal() ? range.end() : Math.min(publication, range.end());
      var before = position();
      if (through <= before.coveredThrough()) return;
      if (through < before.cursor()) throw new IllegalStateException("MODE_COVERAGE_BEHIND_EXPLANATION");

      // 区间先入输出，同一覆盖域的边界才能推进。W=25 已发到25，下一次只从25解释。
      emit(before, through, publication, output);
      output.emit("out", record(IntervalCoverageContract.COVERAGE_BOUNDARY, device(), publication,
          Map.of("coverageDomain", new TextValue(domain.value()), "closedThrough", timestamp(through)),
          "GOOD", new RecordChange.Append()));
      save(new Position(through, before.mode(), through));
    }

    private void emit(Position before, long through, long publication, OutputCollector output) {
      if (before.cursor() == through) return;
      var device = device();
      String identity = String.join("\n", device.value(), domain.value(), Long.toString(before.cursor()), Long.toString(through));
      var digest = PackageDigest.ofBytes(identity.getBytes(StandardCharsets.UTF_8));
      output.emit("out", record(IntervalCoverageContract.MODE_INTERVAL, device, publication, Map.of(
          "coverageDomain", new TextValue(domain.value()), "intervalId", new TextValue("interval-" + digest.value().substring(7)),
          "mode", new TextValue(before.mode().name()), "start", timestamp(before.cursor()), "end", timestamp(through)),
          before.mode() == Mode.UNKNOWN ? "UNKNOWN" : "GOOD", new RecordChange.Append()));
    }

    private Position position() {
      var stored = (ObjectValue) read(state(POSITION));
      return stored == null ? new Position(range.start(), Mode.UNKNOWN, range.start())
          : new Position(number(stored, "cursor"), Mode.valueOf(text(stored, "mode")), number(stored, "coveredThrough"));
    }

    private void save(Position value) {
      state(POSITION).update(new ObjectValue(Map.of("cursor", new Int64Value(value.cursor()),
          "mode", new TextValue(value.mode().name()), "coveredThrough", new Int64Value(value.coveredThrough()))));
    }
  }
}
