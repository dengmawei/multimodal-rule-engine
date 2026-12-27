package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GroupTemperatureSnapshotTest {
  private static AssetBindingSnapshot assets() throws Exception {
    var ref = new SnapshotRef(new Identity("plant-a"), new Identity("G1"), new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    return new AssetBindingSnapshotJsonCodec().read(Files.readString(
        Path.of("../build-verification/src/test/resources/point-contracts/v1/snapshot-1.json")),
        ref, new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
  }

  private static Reading input(AssetBindingSnapshot asset, String device, long position, long at, double value) {
    return new Reading(new RecordPosition(asset.stream().ref(), 0, position), new Identity(device), at,
        asset.stream().fields().get(0), new Float64Value(value));
  }

  @Test void expiredMemberBreaksCompletenessExactlyAtTheExclusiveEnd() throws Exception {
    var snapshot = assets();
    var first = input(snapshot, "D1", 0, 0, 80);
    var second = input(snapshot, "D2", 1, 39999, 92);
    var good = GroupTemperatureSnapshot.capture(snapshot, List.of(first, second), 39999, 40000, 2);
    var fields = good.payload().values();
    assertEquals(new DecimalValue(new BigDecimal("86.000000")), fields.get("meanTemperature"));
    assertEquals(new TimestampValue(40, 0), fields.get("validUntil"));
    assertEquals(new TextValue(snapshot.ref().contentDigest().value()), fields.get("membersVersion"));
    assertEquals(new RecordChange.Upsert(snapshot.ref().groupId(), new Revision("2")), good.change());

    var next = input(snapshot, "D2", 2, 40000, 95);
    for (var readings : List.of(List.of(first, next), List.of(next))) {
      var missing = GroupTemperatureSnapshot.capture(snapshot, readings, 40000, 40000, 3);
      assertEquals(Quality.unknown(), missing.quality());
      assertEquals(NullValue.INSTANCE, missing.payload().values().get("meanTemperature"));
      assertEquals(new BooleanValue(false), missing.payload().values().get("membersComplete"));
    }
  }

  @Test void wrongDeviceDuplicateAndUnobservedClockDoNotSupplyEvidence() throws Exception {
    var snapshot = assets();
    var first = input(snapshot, "D1", 0, 1000, 90);
    for (var readings : List.of(List.of(first, first), List.of(input(snapshot, "D3", 1, 1000, 90)),
        List.of(input(snapshot, "D2", 2, 999, 90)), List.of(input(snapshot, "D2", 3, 1001, 90))))
      assertThrows(IllegalArgumentException.class,
          () -> GroupTemperatureSnapshot.capture(snapshot, readings, 1000, 40000, 3));
  }
}
