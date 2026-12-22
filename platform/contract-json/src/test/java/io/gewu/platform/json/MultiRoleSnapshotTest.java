package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.SourceCatalog.PointKey;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class MultiRoleSnapshotTest {
  private static final Identity SPACE = new Identity("plant-a");
  private static final Identity GROUP = new Identity("G1");
  private static final ReadScope SCOPE = new ReadScope(SPACE, Set.of(GROUP));
  private static final SnapshotRef SAME = ref("3", "8809b12ec6ae20dea0cd784b8dd4cfe8ebd3ecb0501a13481882e03143267597");
  private static final SnapshotRef CROSS = ref("4", "8a06b1ca43d7bb76ad51d44dc2c9deeef8a9f7c25c927fb288e22980f481f97c");
  private final AssetBindingSnapshotJsonCodec codec = new AssetBindingSnapshotJsonCodec();

  private static SnapshotRef ref(String revision, String digest) {
    return new SnapshotRef(SPACE, GROUP, new Revision(revision), new PackageDigest("sha256:" + digest));
  }

  private String sample(String name) throws IOException {
    return Files.readString(Path.of("src/test/resources/asset-snapshot/v2", name + ".json"));
  }

  private List<Reading> readings(String mode, String device) throws IOException {
    var directory = Path.of("src/test/resources/source-catalog/v1", mode);
    var stream = new DataStreamJsonCodec().readStream(Files.readString(directory.resolve("stream.json")));
    var source = new SourceCatalogJsonCodec();
    var first = Files.readAllLines(directory.resolve("records.jsonl")).get(0);
    return source.parse(stream, source.readRecord(first.replace("D001", device)));
  }

  private MultiRoleSnapshot read(SnapshotRef expected) throws IOException {
    var json = sample("snapshot-" + expected.revision().value());
    var snapshot = assertInstanceOf(MultiRoleSnapshot.class, codec.readAny(json, expected, SCOPE));
    var frozen = codec.freezeRoles(SPACE, GROUP, expected.revision(), snapshot.content());
    assertEquals(snapshot, frozen);
    assertEquals(JsonSupport.parse(json), JsonSupport.parse(codec.writeRoles(frozen)));
    return snapshot;
  }

  @Test
  void sameCodeAtSamePositionStaysIsolatedAndOneDeviceCanFillBothRoles() throws IOException {
    var snapshot = read(SAME);
    var resolver = snapshot.resolver();
    var local = readings("local", "D001");
    var hybrid = readings("hybrid", "D001");
    for (int index = 0; index < 2; index++) {
      var a = resolver.resolve(local.get(index)).orElseThrow();
      var b = resolver.resolve(hybrid.get(index)).orElseThrow();
      var role = index == 0 ? "inlet" : "outlet";
      assertEquals(a.reading().deviceId(), b.reading().deviceId());
      assertNotEquals(PointKey.of(a.reading()), PointKey.of(b.reading()));
      assertEquals(new Identity("P001." + role), a.target().businessPoint().businessPointId());
      assertEquals(new Identity("P002." + role), b.target().businessPoint().businessPointId());
      assertEquals(new Identity(role), a.target().componentRole());
      assertEquals(new Identity("pump"), b.target().memberRole());
      assertEquals(SAME, a.snapshotRef());
    }
    assertEquals(new PublicValue.Float64Value(100), snapshot.content().members()
        .get(new Identity("P001")).attributes().get(new Identity("ratedPower")).value());
  }

  @Test
  void rebindAcrossDevicesPreservesBusinessIdentityAndOldResolver() throws IOException {
    var old = read(SAME).resolver();
    var current = read(CROSS).resolver();
    var local = readings("local", "D001");
    var remote = readings("hybrid", "D002");
    var previous = old.resolve(local.get(1)).orElseThrow().target();
    var inlet = current.resolve(local.get(0)).orElseThrow().target();
    var outlet = current.resolve(remote.get(1)).orElseThrow().target();
    assertEquals(new Identity("P001"), inlet.businessPoint().assetId());
    assertEquals(inlet.businessPoint().assetId(), outlet.businessPoint().assetId());
    assertEquals(previous.businessPoint(), outlet.businessPoint());
    assertEquals(new Revision("1"), previous.binding().point().bindingRevision());
    assertEquals(new Revision("2"), outlet.binding().point().bindingRevision());
    assertEquals(new Revision("1"), inlet.binding().point().bindingRevision());
    assertTrue(current.resolve(local.get(1)).isEmpty());
    assertTrue(current.resolve(remote.get(0)).isEmpty());
    assertTrue(old.resolve(remote.get(1)).isEmpty());
    assertTrue(old.resolve(local.get(1)).isPresent());

    var wire = new DataStreamJsonCodec();
    var json = wire.writeReading(remote.get(0));
    for (var changed : List.of(json.replace("plant-a", "plant-b"), json.replace("MPa", "bar"),
        json.replace("\"parserRevision\":\"2\"", "\"parserRevision\":\"1\"")))
      assertThrows(PointContractException.class, () -> current.resolve(wire.readReading(changed)));
  }

  @Test
  void missingPumpOutletDoesNotShrinkTheConfirmedProducerScope() throws IOException {
    var seed = read(SAME).content();
    var local = readings("local", "D001").get(0).source().stream();
    var stream = seed.streams().stream().filter(s -> s.ref().equals(local)).findFirst().orElseThrow();
    var members = new HashMap<Identity, MultiRoleSnapshot.Member>();
    var bindings = new HashMap<Identity, Map<Identity, MultiRoleSnapshot.RoleBinding>>();
    var pumps = Files.readAllLines(Path.of("../build-support/local-integration/pump-samples/v1/pumps.csv"));
    for (var row : pumps.subList(1, pumps.size())) {
      var columns = row.split(",", -1);
      if (!columns[4].isEmpty()) {
        assertEquals("P062", columns[0]);
        continue;
      }
      var asset = new Identity(columns[0]);
      var power = new MultiRoleSnapshot.Attribute(new PublicValue.Float64Value(Double.parseDouble(columns[5])), "kW");
      members.put(asset, new MultiRoleSnapshot.Member(new Identity("pump"), Map.of(new Identity("ratedPower"), power)));
      var points = new HashMap<Identity, MultiRoleSnapshot.RoleBinding>();
      for (int index : List.of(2, 3)) {
        if (columns[index].isEmpty()) continue;
        var point = columns[index].split("\\.");
        points.put(new Identity(point[1]), new MultiRoleSnapshot.RoleBinding(local, new Binding(
            new Identity(columns[index]), new Identity(point[0]), "properties." + point[1],
            new Identity(columns[0] + "." + point[1]), new Revision("1"))));
      }
      bindings.put(asset, points);
    }
    assertEquals(99, members.size());
    assertEquals(197, bindings.values().stream().mapToInt(Map::size).sum());
    var missing = assertThrows(PointContractException.class, () -> new MultiRoleSnapshot.Content(
        Set.of(stream), seed.componentRoles(), seed.attributeSpecs(), members, bindings));
    assertEquals("BINDING_MISSING", missing.code());
    assertEquals("/bindings/P061/outlet", missing.pointer());

    bindings.get(new Identity("P061")).put(new Identity("outlet"), new MultiRoleSnapshot.RoleBinding(local,
        new Binding(new Identity("D061.outlet"), new Identity("D061"), "properties.outlet",
            new Identity("P061.outlet"), new Revision("1"))));
    var repaired = new MultiRoleSnapshot.Content(Set.of(stream), seed.componentRoles(), seed.attributeSpecs(),
        members, bindings);
    var snapshot = codec.freezeRoles(SPACE, new Identity("pressure-producers"), new Revision("1"), repaired);
    var scope = new ReadScope(SPACE, Set.of(snapshot.ref().groupId()));
    assertEquals(snapshot, codec.readAny(codec.writeRoles(snapshot), snapshot.ref(), scope));
    assertEquals(198, repaired.bindings().values().stream().mapToInt(Map::size).sum());
    var outlet = readings("local", "D061").get(1);
    var resolved = snapshot.resolver().resolve(outlet).orElseThrow();
    assertEquals(new Identity("P061.outlet"), resolved.target().businessPoint().businessPointId());
  }

  @Test
  void bothV1DigestsAndOriginalReaderStayCompatibleAlongsideV2() throws IOException {
    for (var expected : List.of(
        ref("1", "e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"),
        ref("2", "73267d834472d634d054a75d2a4f00cc456bd2a780fa4a11a15c0466d35a9cda"))) {
      var json = Files.readString(Path.of("../build-verification/src/test/resources/point-contracts/v1",
          "snapshot-" + expected.revision().value() + ".json"));
      var original = codec.read(json, expected, SCOPE);
      assertEquals(original, codec.readAny(json, expected, SCOPE));
      assertEquals(JsonSupport.parse(json), JsonSupport.parse(codec.write(original)));
      var mislabeled = (ObjectNode) JsonSupport.parse(json);
      mislabeled.put("formatVersion", 2);
      var error = assertThrows(WireException.class, () -> codec.read(mislabeled.toString(), expected, SCOPE));
      assertEquals("UNSUPPORTED_VERSION", error.diagnostic().code());
      assertEquals("/formatVersion", error.diagnostic().location().jsonPointer());
      assertEquals(CROSS, read(CROSS).ref());
    }
    var v2 = sample("snapshot-3");
    assertThrows(WireException.class, () -> codec.read(v2, SAME, SCOPE));
    assertThrows(WireException.class, () -> codec.readAny(v2, CROSS, SCOPE));
  }

  @Test
  void rejectMutationsAndRecoverOnlyWithTheOriginalBody() throws IOException {
    var json = sample("snapshot-3");
    for (var change : JsonSupport.parse(sample("invalid-snapshots"))) {
      var root = JsonSupport.parse(json);
      var path = change.get("path").stringValue();
      int slash = path.lastIndexOf('/');
      var parent = (ObjectNode) root.at(path.substring(0, slash));
      String key = path.substring(slash + 1);
      assertTrue(parent.has(key), path);
      if (change.has("value")) parent.set(key, change.get("value"));
      else parent.remove(key);
      var error = assertThrows(WireException.class, () -> codec.readAny(root.toString(), SAME, SCOPE), path);
      assertEquals(change.get("code").stringValue(), error.diagnostic().code(), path);
      if ("SCOPE_DENIED".equals(error.diagnostic().code()))
        assertEquals("", error.diagnostic().location().jsonPointer());
    }
    var denied = assertThrows(WireException.class,
        () -> codec.readAny("invalid", SAME, new ReadScope(SPACE, Set.of())));
    assertEquals("SCOPE_DENIED", denied.diagnostic().code());
    var collision = (ObjectNode) JsonSupport.parse(sample("snapshot-4"));
    ((ObjectNode) collision.at("/content/bindings/P001/outlet/point")).put("deviceId", "D001");
    var duplicate = assertThrows(WireException.class, () -> codec.readAny(collision.toString(), CROSS, SCOPE));
    assertEquals("DUPLICATE_BINDING", duplicate.diagnostic().code());
    assertEquals(SAME, read(SAME).ref());
  }
}
