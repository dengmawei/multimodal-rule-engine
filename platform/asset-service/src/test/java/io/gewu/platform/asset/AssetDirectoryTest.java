package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.PointField;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.WireException;
import java.util.*;
import org.junit.jupiter.api.*;

class AssetDirectoryTest {
  private final AssetDirectory directory = AssetDirectory.empty();
  private final Origin origin = new Origin("plant-a", "pump-temperature", "1", "3", "source");
  private final Spec spec = new Spec("pump.driveTemperature", "驱动端温度", "de", "FLOAT64", "℃");
  private final DataStreamContract stream = stream(ValueType.Primitive.FLOAT64, "℃");

  private DataStreamContract stream(ValueType type, String unit) {
    return new DataStreamContract(1, origin.ref(), List.of(
        new PointField("properties.de", new Identity("de"), type, unit),
        new PointField("properties.nde", new Identity("nde"), type, unit)));
  }

  @BeforeEach
  void setup() {
    directory.createTemplate("pump", "0", "循环泵", List.of(spec));
    for (int i = 1; i <= 3; i++) {
      directory.createAsset("P10" + i, "0", "循环泵 " + i, "pump", "1",
          List.of(new Inherited(spec.templatePointId(), "bp10" + i + "de")));
    }
  }

  private void bind(int asset, int device, String expected) {
    directory.bind(directory.asset("P10" + asset, expected), "bp10" + asset + "de", origin,
        "cp" + device + "de", "D" + device, "properties.de", stream);
  }

  @Test
  void multiRoleSelectionRequiresExactMembershipAndUsesDirectoryRevisions() {
    var member = new MultiRoleSnapshot.Member(new Identity("pump"), Map.of());
    var roles = Map.of(new Identity("drive"), new Identity(spec.templatePointId()));
    var first = new Identity("P101");
    var second = new Identity("P102");
    var selection = new RoleSelection(roles, Map.of(), Map.of(first, member, second, member));
    var partial = new RoleSelection(roles, Map.of(), Map.of(first, member));
    bind(1, 1, "1");
    directory.members("G1", "0", List.of("P101", "P102"));
    var group = directory.group("G1", "1");
    assertEquals("SCOPE_MISMATCH", assertThrows(WireException.class,
        () -> directory.selectRoles(group, partial, ignored -> stream)).diagnostic().code());
    assertEquals("BINDING_MISSING", assertThrows(WireException.class,
        () -> directory.selectRoles(group, selection, ignored -> stream)).diagnostic().code());

    bind(2, 2, "1");
    bind(1, 3, "2");
    var loads = new ArrayList<Origin>();
    var content = directory.selectRoles(directory.group("G1", "3"), selection, source -> {
      loads.add(source);
      return stream;
    });
    assertEquals(List.of(origin), loads);
    var drive = new Identity("drive");
    assertEquals(new Revision("2"), content.bindings().get(first).get(drive).point().bindingRevision());
    assertEquals(new Revision("1"), content.bindings().get(second).get(drive).point().bindingRevision());
    assertThrows(UnsupportedOperationException.class, () -> content.bindings().get(first).clear());
  }

  @Test
  void onlyTheSelectedInstanceCanBeExtendedAndInheritanceCannotBeOverridden() {
    var extension = new Extension("local", "出口压力", "pressure", "FLOAT64", "kPa");
    directory.extend(directory.asset("P101", "1"), extension);

    assertEquals(2, directory.asset("P101", "2").points().size());
    assertEquals(1, directory.asset("P102", "1").points().size());
    assertEquals(List.of(spec), directory.templates().get("pump").points());
    assertThrows(IllegalArgumentException.class, () -> directory.asset("P101", "1"));
    assertThrows(WireException.class, () -> directory.extend(directory.asset("P102", "1"), extension));
    assertThrows(WireException.class, () -> directory.createAsset("P104", "0", "泵", "pump", "1",
        List.of(new Inherited("unknown", "new"))));
  }

  @Test
  void fieldTypeAndUnitMustAllMatch() {
    var asset = directory.asset("P101", "1");
    var field = assertThrows(WireException.class,
        () -> directory.bind(asset, "bp101de", origin, "cp1nde", "D1", "properties.nde", stream));
    assertEquals("FIELD_MISMATCH", field.diagnostic().code());
    var type = assertThrows(WireException.class, () -> directory.bind(asset, "bp101de", origin,
        "cp1de", "D1", "properties.de", stream(ValueType.Primitive.INT32, "℃")));
    assertEquals("TYPE_MISMATCH", type.diagnostic().code());
    var unit = assertThrows(WireException.class, () -> directory.bind(asset, "bp101de", origin,
        "cp1de", "D1", "properties.de", stream(ValueType.Primitive.FLOAT64, "K")));
    assertEquals("UNIT_MISMATCH", unit.diagnostic().code());
    assertNull(directory.asset("P101", "1").points().get(0).binding());
  }

  @Test
  void missingMembersRebindingAndRemovalAreVisibleWithoutChangingOriginal() {
    bind(1, 1, "1");
    bind(2, 2, "1");
    directory.members("G1", "0", List.of("P101", "P102"));
    var group = directory.group("G1", "1");
    var selection = directory.select(group, spec.templatePointId());
    var original = new AssetBindingSnapshotJsonCodec().freeze(new Identity("G1"), new Revision("1"),
        stream, spec.contract(), group.members().stream().map(Identity::new).toList(), selection.bindings());

    directory.members("G1", "1", List.of("P101", "P102", "P103"));
    var candidate = directory.group("G1", "2");
    var incomplete = directory.select(candidate, spec.templatePointId());
    var impact = AssetManagement.difference(original, candidate.members(), incomplete.bindings(),
        incomplete.missing(), false);
    assertEquals(List.of("P103"), impact.missing());
    assertEquals(impact.missing(), impact.added());
    assertEquals(impact.missing(), impact.bindingChanges());

    bind(3, 3, "1");
    bind(1, 4, "2");
    assertThrows(IllegalArgumentException.class, () -> directory.group("G1", "2"));
    directory.members("G1", "4", List.of("P101", "P103"));
    var changed = directory.group("G1", "5");
    var latest = directory.select(changed, spec.templatePointId());
    var diff = AssetManagement.difference(original, changed.members(), latest.bindings(), latest.missing(), false);
    assertEquals(List.of("P102"), diff.removed());
    assertEquals(List.of("P101", "P102", "P103"), diff.bindingChanges());
    assertEquals(new Revision("2"), latest.bindings().get(new Identity("P101")).bindingRevision());
    assertEquals(new Identity("D1"), original.bindings().get(new Identity("P101")).deviceId());
  }

  @Test
  void repeatedMembersAndDuplicateSourcesCannotProduceASnapshot() {
    assertThrows(WireException.class, () -> directory.members("G1", "0", List.of("P101", "P101")));
    bind(1, 1, "1");
    bind(2, 1, "1");
    directory.members("G1", "0", List.of("P101", "P102"));
    var error = assertThrows(WireException.class,
        () -> directory.select(directory.group("G1", "1"), spec.templatePointId()));
    assertEquals("DUPLICATE_BINDING", error.diagnostic().code());
    assertEquals("/bindings/P102/deviceId", error.diagnostic().location().jsonPointer());
  }

  @Test
  void pageAndBatchBoundariesFailBeforeOpeningStorage() {
    var service = new AssetManagement(null, null);
    var space = new Identity("plant-a");
    var writer = new AssetManagement.Access(space, true, Long.MAX_VALUE);
    var reader = new AssetManagement.Access(space, false, Long.MAX_VALUE);
    var expired = new AssetManagement.Access(space, true, 1);
    var request = new AssetManagement.Creation("P001", "0", "泵", "pump", "1", List.of());

    assertThrows(SecurityException.class, () -> service.page(expired, Kind.ASSET, null, 1));
    assertThrows(SecurityException.class, () -> service.assets(reader, List.of(request)));
    for (int bad : List.of(0, 101)) {
      assertEquals("PAGE_LIMIT", assertThrows(IllegalArgumentException.class,
          () -> service.page(reader, Kind.GROUP, null, bad)).getMessage());
      assertEquals("BATCH_LIMIT", assertThrows(IllegalArgumentException.class,
          () -> service.assets(writer, Collections.nCopies(bad, request))).getMessage());
    }
  }

  @Test
  void expiredOrReadonlyDelegationFailsBeforeDatabaseAccess() {
    var service = new AssetManagement(null, null);
    var space = new Identity("plant-a");
    var expired = new AssetManagement.Access(space, true, 1);
    var reader = new AssetManagement.Access(space, false, Long.MAX_VALUE);
    assertThrows(SecurityException.class, () -> service.directory(expired));
    assertThrows(SecurityException.class, () -> service.members(reader, "G1", "0", List.of("P101")));
  }
}
