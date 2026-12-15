package io.gewu.platform.contracts;

import static io.gewu.platform.contracts.PublicValue.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ContractsTest {
  @Test
  void digestIsOfOriginalBytesAndCanonical() {
    assertEquals(
        "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        PackageDigest.ofBytes("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)).value());
    for (String s : List.of("abc", "sha256:" + "A".repeat(64), "sha256:" + "a".repeat(63)))
      assertThrows(IllegalArgumentException.class, () -> new PackageDigest(s));
  }

  @Test
  void idsAndRevisionsAreNotLossyOrSilentlyNormalized() {
    assertThrows(IllegalArgumentException.class, () -> new Identity(" "));
    assertThrows(IllegalArgumentException.class, () -> new Identity("a\nb"));
    assertThrows(IllegalArgumentException.class, () -> new Revision("01"));
    assertTrue(new Revision("9007199254740993").compareTo(new Revision("9007199254740992")) > 0);
    assertNotEquals(
        new RequestIdentity(new Identity("A"), new Identity("u"), "UPLOAD", new Identity("r")),
        new RequestIdentity(new Identity("B"), new Identity("u"), "UPLOAD", new Identity("r")));
  }

  @Test
  void publicValuesAreImmutableAndMissingIsDistinct() {
    Map<String, PublicValue> source = new LinkedHashMap<>();
    source.put("n", NullValue.INSTANCE);
    ObjectValue value = new ObjectValue(source);
    source.put("n", new TextValue("changed"));
    assertEquals(NullValue.INSTANCE, value.field("n").value());
    assertFalse(value.field("absent").present());
    assertThrows(IllegalStateException.class, () -> value.field("absent").value());
    byte[] bytes = {1, 2};
    BytesValue b = new BytesValue(bytes);
    bytes[0] = 7;
    b.value()[0] = 8;
    assertArrayEquals(new byte[] {1, 2}, b.value());
    assertEquals(new BytesValue(new byte[] {1, 2}), b);
    assertThrows(UnsupportedOperationException.class, () -> value.values().clear());
  }

  @Test
  void numericAndTimeValuesRejectInvalidRepresentation() {
    assertEquals(
        "12345678901234567890.1200",
        new DecimalValue(new BigDecimal("12345678901234567890.1200")).value().toPlainString());
    assertThrows(IllegalArgumentException.class, () -> new Float64Value(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> new Float64Value(Double.POSITIVE_INFINITY));
    assertThrows(IllegalArgumentException.class, () -> new TimestampValue(1, 1_000_000_000));
    assertEquals(
        Instant.ofEpochSecond(-1, 999_999_999), new TimestampValue(-1, 999_999_999).instant());
  }

  @Test
  void manifestRejectsUnsafePathsAndUnsupportedProfileButNotOpaqueDisplayNames() {
    Manifest m = Fixtures.manifest();
    assertEquals("gewu.transform.unit-convert", m.operatorType());
    for (String path : List.of("../x", "/x", "C:/x", "a\\b", "a/../x", "a//b", "https://x"))
      assertThrows(IllegalArgumentException.class, () -> new PackagePath(path));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Manifest.Compatibility(1, 1, 25, "wp01-candidate-1"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Manifest.Backend(
                "spring-boot",
                new PackagePath("backend/operator.jar"),
                null,
                "a.Planner",
                "a.Factory"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Manifest.Compatibility(0, 1, 17, "wp01-candidate-1"));
  }

  @Test
  void optionalCapabilitiesRequireExplicitFallbackAndProvidedDoesNotGrantSupport() {
    var r =
        CapabilityNegotiator.negotiate(
            Set.of("state"),
            Map.of("preview", CapabilityNegotiator.Fallback.OMIT_FEATURE),
            Set.of());
    assertFalse(r.accepted());
    assertEquals(Set.of("state"), r.missingRequired());
    assertEquals(Set.of("preview"), r.omittedOptional());
    assertTrue(
        CapabilityNegotiator.negotiate(
                Set.of(), Map.of("preview", CapabilityNegotiator.Fallback.OMIT_FEATURE), Set.of())
            .accepted());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CapabilityNegotiator.negotiate(
                Set.of("x"), Map.of("x", CapabilityNegotiator.Fallback.OMIT_FEATURE), Set.of("x")));
  }

  @Test
  void referencesCannotExpirePersistentResponsibilitiesOrClaimRelease() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PackageReference(
                new Identity("r"),
                new Identity("s"),
                Fixtures.digest(),
                PackageReference.Purpose.RECOVERY,
                "service",
                new Identity("run"),
                new Revision("2"),
                Instant.now()));
    var r =
        new PackageReference(
            new Identity("r"),
            new Identity("s"),
            Fixtures.digest(),
            PackageReference.Purpose.PAGE_PREVIEW,
            "session",
            new Identity("p"),
            new Revision("2"),
            Instant.EPOCH);
    assertEquals(Instant.EPOCH, r.authorizationExpiresAt());
  }

  @Test
  void previewDescriptorHasNoPersistedGraphAndHasBoundIdentities() {
    var p = Fixtures.preview();
    assertNull(p.persistedGraphRevision());
    assertEquals("PACKAGE_PREVIEW", p.contextKind());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PreviewContext(
                p.sessionId(),
                p.pageInstanceId(),
                p.nodeId(),
                p.packageDigest(),
                p.spaceId(),
                "GRAPH",
                p.editRevision(),
                p.contextRevision(),
                null,
                false,
                Set.of()));
  }

  @Test
  void longJsonPointersHaveLinearValidationAndInvalidEscapesAreRejected() {
    String pointer = "/" + "a".repeat(30000) + "/~0/~1";
    assertDoesNotThrow(() -> new Diagnostic.Location(null, pointer, null));
    for (String invalid : List.of("x", "/~", "/~2"))
      assertThrows(
          IllegalArgumentException.class, () -> new Diagnostic.Location(null, invalid, null));
  }
}
