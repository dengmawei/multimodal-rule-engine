package io.gewu.platform.contracts;

import static io.gewu.platform.contracts.MeteringScope.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class MeteringScopeTest {
  private static final Identity A = new Identity("root");
  private static final Identity B = new Identity("middle");
  private static final Identity C = new Identity("leaf");
  private static final Set<Identity> AREA = Set.of(new Identity("line"));
  private static final AssetResourceRef REF = new AssetResourceRef(
      new Identity("plant"), AssetResourceRef.Kind.METERING_SCOPE, new Identity("electricity"), new Revision("1"));

  private static Point meter(Identity id, Identity... children) {
    return new Point(id, Direction.IMPORT, "kWh", MultiplierOwner.RULE,
        new BigDecimal("2.50"), AREA, true, Set.of(children));
  }

  @Test void detectsIndirectContainmentEvenWithoutSelectingTheIntermediateMeter() {
    var scope = new MeteringScope(REF, 0, 100, List.of(meter(A, B), meter(B, C), meter(C)));
    assertEquals("INCLUDED_METER", assertThrows(PointContractException.class,
        () -> scope.requireAdditive(List.of(A, C), AREA, 0, 100)).code());
    assertEquals(2, scope.columns(List.of(A, C), 0, 100).size());
    assertEquals("UNKNOWN_METER", assertThrows(PointContractException.class,
        () -> scope.columns(List.of(new Identity("absent")), 0, 100)).code());
  }

  @Test void rejectsInvalidCoverageGraphAndUnusableMultiplierAtPublication() {
    invalid("DUPLICATE_METER", meter(A), meter(A));
    invalid("UNKNOWN_METER", meter(A, B));
    invalid("METER_INCLUSION_CYCLE", meter(A, B), meter(B, C), meter(C, A));
    invalid("INCONSISTENT_COVERAGE", meter(A, B), new Point(B, Direction.IMPORT, "kWh",
        MultiplierOwner.SOURCE, BigDecimal.ONE, Set.of(new Identity("elsewhere")), true, Set.of()));
    assertEquals("INVALID_MULTIPLIER", assertThrows(PointContractException.class,
        () -> new Point(A, Direction.IMPORT, "kWh", MultiplierOwner.RULE,
            BigDecimal.ZERO, AREA, true, Set.of())).code());
  }

  private static void invalid(String code, Point... points) {
    assertEquals(code, assertThrows(PointContractException.class,
        () -> new MeteringScope(REF, 0, 100, List.of(points))).code());
  }
}
