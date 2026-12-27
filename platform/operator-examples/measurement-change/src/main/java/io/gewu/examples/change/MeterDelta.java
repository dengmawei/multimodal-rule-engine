package io.gewu.examples.change;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.gewu.examples.change.Measurements.*;
import static io.gewu.examples.change.MeterBinding.Continuity;
import static io.gewu.platform.contracts.IntervalCoverageContract.*;

/** 只生成原始区间和同域解释进度。跨班分配、整窗完整性及发布由下游分别裁决。 */
public final class MeterDelta extends AdjacentMeasurements {
  public static final class Planner extends ChangePlanner {
    public Planner() {
      super(true, "spaceId", "scopeId", "scopeVersion", "direction", "multiplierOwner", "continuity", "modulus");
    }

    @Override EventContract outputContract(ObjectValue config) { return IntervalCoverageContract.contract(); }
    @Override void validate(ObjectValue config) { MeterBinding.validate(config); }

    @Override Map<Identity, PackageDigest> dependencies(ObjectValue config, Map<Identity, ResourceSnapshot> resources) {
      var snapshot = MeterBinding.bind(config, resources).snapshot();
      return Map.of(snapshot.resourceId(), snapshot.contentDigest());
    }
  }

  public static final class Factory implements OperatorFactory {
    @Override public MeterDelta create(ResolvedNode node, OperatorContext context) {
      return new MeterDelta(node, context);
    }
  }

  private final MeterBinding binding;
  private final Continuity mode;
  private final BigDecimal modulus;
  private final String domain;

  private MeterDelta(ResolvedNode node, OperatorContext context) {
    super(node, context, true);
    var config = node.canonicalConfig().value();
    binding = MeterBinding.bind(config, context.resources());
    var snapshot = binding.snapshot();
    if (!snapshot.contentDigest().equals(node.fixedDependencies().get(snapshot.resourceId())))
      throw new IllegalArgumentException("METER_SCOPE_CHANGED");
    mode = Continuity.valueOf(string(config, "continuity"));
    modulus = MeterBinding.modulus(config);
    domain = "meter-" + digest(string(config, "spaceId"), string(config, "scopeId"),
        string(config, "scopeVersion"), string(config, "direction"), string(config, "field"));
  }

  private static String digest(String... parts) {
    return PackageDigest.ofBytes(String.join("\n", parts).getBytes(StandardCharsets.UTF_8)).value().substring(7);
  }

  private boolean outside(BigDecimal value) {
    return value.signum() < 0 || modulus != null && value.compareTo(modulus) >= 0;
  }

  @Override Reading check(PublicValue key, Reading reading) {
    binding.require(key, reading.at());
    if (!reading.valid()) return reading;
    if (outside(reading.value())) return reading.mark("OUT_OF_RANGE");
    if (reading.reference("generation") == null && mode == Continuity.SOURCE_PAIR)
      return reading.mark("MISSING_GENERATION");
    return reading;
  }

  private record Segment(BigDecimal quantity, String reason, Reading next) {}

  private static Segment missing(String reason, Reading next) { return new Segment(null, reason, next); }

  private Segment compare(Reading left, Reading right, MeteringScope.Point point) {
    if (!right.valid()) return missing(right.status(), right);
    if (!left.valid()) return missing("REBUILD", right);

    boolean replaced = !Objects.equals(left.reference("generation"), right.reference("generation"));
    var terminal = right.number("oldTerminal");
    var predecessor = right.reference("previousSample");
    boolean paired = left.id().equals(predecessor);
    if (replaced && (terminal == null || !paired || outside(terminal)))
      return missing("MISSING_TERMINAL", right);
    if (!replaced && terminal != null) return missing("UNEXPECTED_TERMINAL", right);

    // 交接时右端同时持有旧代终值和新代初值。前段只用旧表终值，新初值留给下段。
    var difference = (replaced ? terminal : right.value()).subtract(left.value());
    var evidence = right.data().values().get("rollovers");
    boolean falling = difference.signum() < 0;
    Reading next = falling && !replaced ? right.mark("SUSPECT_DROP") : right;
    if (Math.subtractExact(right.at(), left.at()) > maxGap) return missing("GAP_EXCEEDED", next);

    if (mode == Continuity.SOURCE_PAIR) {
      if (!paired || !(evidence instanceof Int64Value wraps)) return missing("UNPROVEN_CONTINUITY", next);
      if (wraps.value() < 0 || wraps.value() > 1) return missing("UNSUPPORTED_ROLLOVERS", next);
      if (wraps.value() == 1) {
        if (modulus == null) return missing("MISSING_MODULUS", next);
        difference = difference.add(modulus);
      }
    } else if (predecessor != null && !paired
        || evidence != NullValue.INSTANCE && !new Int64Value(0).equals(evidence)) {
      return missing("CONTRADICTORY_EVIDENCE", next);
    }
    if (difference.signum() < 0) return missing("SUSPECT_DROP", next);

    // 回绕和减法在同一表底尺度完成。来源已经处理的倍率只作审计，绝不再次乘入。
    if (point.multiplierOwner() == MeteringScope.MultiplierOwner.RULE)
      difference = difference.multiply(point.multiplier());
    return new Segment(exact(difference), null, right);
  }

  @Override Reading explain(PublicValue key, Reading left, Reading right, long publication, OutputCollector out) {
    var point = binding.require(key, right.at());
    if (left == null) return right;
    var segment = compare(left, right, point);

    // 区间身份只取计量域、点和两端时刻。交接后仍在同一域，重投和重启不产生新身份。
    String id = "interval-" + digest(domain, point.pointId().value(),
        Long.toString(left.at()), Long.toString(right.at()));
    boolean known = segment.quantity() != null;
    out.emit("out", output(QUANTITY_INTERVAL, key, publication, Map.of(
        "coverageDomain", text(domain), "intervalId", text(id),
        "start", stamp(left.at()), "end", stamp(right.at()), "unit", text(point.unit()),
        "quality", text(known ? "KNOWN" : "UNKNOWN"), "quantity", decimal(segment.quantity()),
        "reason", known ? NullValue.INSTANCE : text(segment.reason())), known ? "GOOD" : "UNKNOWN"));
    out.emit("out", output(COVERAGE_BOUNDARY, key, publication,
        Map.of("coverageDomain", text(domain), "closedThrough", stamp(right.at())), "GOOD"));
    return segment.next();
  }
}
