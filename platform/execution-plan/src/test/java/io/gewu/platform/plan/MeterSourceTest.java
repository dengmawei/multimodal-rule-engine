package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.contracts.ValueType.Primitive.*;
import static org.junit.jupiter.api.Assertions.*;

class MeterSourceTest {
  private static Identity id(String value) { return new Identity(value); }

  private final Revision version = new Revision("1");
  private final StreamRef stream = new StreamRef(id("plant"), id("kafka.local.topic"), id("line"), version, version);
  private final DataStreamContract contract = new DataStreamContract(1, stream, List.of(
      new PointField("properties.reading", id("reading"), FLOAT64, "kWh"),
      new PointField("properties.sampleId", id("sampleId"), STRING, "1"),
      new PointField("properties.meter", id("meter"), STRING, "1"),
      new PointField("properties.previousSample", id("previousSample"), STRING, "1"),
      new PointField("properties.rollovers", id("rollovers"), INT64, "1")));
  private final AssetBindingSnapshot assets = new AssetBindingSnapshot(1, new SnapshotRef(stream.spaceId(),
      id("G1"), version, PackageDigest.ofBytes(new byte[]{1})), contract,
      new TemplatePoint(id("meter.reading"), id("reading"), FLOAT64, "kWh"),
      List.of(id("P1")), Map.of(id("P1"), new Binding(id("origin"), id("D1"), "properties.reading",
          id("P1.reading"), version)));

  private List<Reading> packet(long position) {
    return new DataStreamJsonCodec().parse(contract, 0, position, """
        {"deviceId":"D1","timestamp":501,"properties":{
          "reading":92.5,"sampleId":"s1","meter":"old","previousSample":"","rollovers":"0"}}
        """);
  }

  @Test void retainsSourcePointTimeAndMissingTerminal() {
    var event = MeterSource.capture(assets, packet(1));
    assertEquals(new TextValue("P1.reading"), event.entityKey());
    assertEquals(501L, event.eventTime().instant().toEpochMilli());
    assertEquals(new DecimalValue(new BigDecimal("92.500000")), event.payload().values().get("value"));
    assertEquals(NullValue.INSTANCE, event.payload().values().get("oldTerminal"));
    assertEquals(NullValue.INSTANCE, event.payload().values().get("previousSample"));
    assertEquals(event, MeterSource.capture(assets, packet(1)));
    assertNotEquals(event.eventId(), MeterSource.capture(assets, packet(2)).eventId());
  }

  @Test void forbidsJoiningFieldsAcrossReports() {
    var original = packet(1);
    var partial = new ArrayList<>(original.subList(0, 4));
    assertThrows(IllegalArgumentException.class, () -> MeterSource.capture(assets, partial));
    partial.add(packet(2).get(4));
    assertThrows(IllegalArgumentException.class, () -> MeterSource.capture(assets, partial));
    partial.set(4, original.get(3));
    assertThrows(IllegalArgumentException.class, () -> MeterSource.capture(assets, partial));
  }
}
