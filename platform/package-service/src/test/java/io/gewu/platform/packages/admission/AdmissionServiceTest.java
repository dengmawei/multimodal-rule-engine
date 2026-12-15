package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** Application contract tests use explicit doubles, not persistence acceptance evidence. */
class AdmissionServiceTest {
  @TempDir Path temp;
  AdmissionStore store;
  ObjectStore objects;
  AdmissionService service;
  final Scope scope = IdentityContractTest.A;
  final String op = "11111111-1111-1111-1111-111111111111";
  final byte[] bytes = {1, 2, 3};

  TestIdentityRealm.Authentication auth() {
    return IdentityContractTest.realm()
        .authenticate("Bearer alice-test-token-32-characters-long", null, IdentityContractTest.NOW);
  }

  Admission row(String phase) {
    return new Admission(
        op,
        "upload",
        scope.tenantId(),
        scope.orgId(),
        scope.spaceId(),
        "alice",
        "PACKAGE_UPLOAD",
        "request",
        null,
        null,
        phase,
        "attempt",
        "key",
        PackageDigest.ofBytes(bytes).value(),
        3L,
        null,
        "etag",
        1,
        null);
  }

  @BeforeEach
  void setup() {
    store = mock(AdmissionStore.class);
    objects = mock(ObjectStore.class);
    service =
        new AdmissionService(
            store, objects, temp, Clock.fixed(IdentityContractTest.NOW, ZoneOffset.UTC));
  }

  @Test
  void organizationReadPermissionAllowsAnotherAccountToQuery() {
    when(store.get(scope, op)).thenReturn(row(Admission.READY));
    var reader =
        IdentityContractTest.realm()
            .authenticate(
                "Bearer reader-test-token-32-characters-long", null, IdentityContractTest.NOW);
    assertEquals(OperationStatus.SUCCEEDED, service.query(reader, scope.spaceId(), op).status());
  }

  @Test
  void unknownWritePreservesOriginalResponsibilityAndClosesInput() throws Exception {
    when(store.get(scope, op)).thenReturn(row(Admission.AWAITING));
    when(store.claim(
            eq(scope),
            eq(op),
            anyString(),
            eq(3L),
            anyString(),
            anyString(),
            eq(AuditActor.user("alice"))))
        .thenAnswer(
            i ->
                new Admission(
                    op,
                    "upload",
                    scope.tenantId(),
                    scope.orgId(),
                    scope.spaceId(),
                    "alice",
                    "PACKAGE_UPLOAD",
                    "request",
                    null,
                    null,
                    Admission.STORING,
                    i.getArgument(4),
                    i.getArgument(5),
                    PackageDigest.ofBytes(bytes).value(),
                    3L,
                    null,
                    null,
                    1,
                    null));
    when(objects.put(anyString(), any(), eq(3L), anyString()))
        .thenThrow(new IOException("simulated unknown"));
    boolean[] closed = {false};
    var in =
        new ByteArrayInputStream(bytes) {
          public void close() {
            closed[0] = true;
          }
        };
    assertEquals(
        "OBJECT_RESULT_UNKNOWN",
        assertThrows(
                AdmissionException.class, () -> service.receive(auth(), scope.spaceId(), op, in))
            .code());
    verify(store, never()).ready(any(), anyString(), anyString(), any(), any(), any());
    assertTrue(closed[0]);
    assertEmpty();
  }

  @Test
  void durableIntentFailureCannotWriteObject() {
    when(store.get(scope, op)).thenReturn(row(Admission.AWAITING));
    when(store.claim(any(), any(), any(), anyLong(), any(), any(), any()))
        .thenThrow(new IllegalStateException("audit persistence unavailable"));
    assertThrows(
        IllegalStateException.class,
        () -> service.receive(auth(), scope.spaceId(), op, new ByteArrayInputStream(bytes)));
    verifyNoInteractions(objects);
    assertEmpty();
  }

  @Test
  void replayIsHashedButCannotOverwrite() {
    when(store.get(scope, op)).thenReturn(row(Admission.READY));
    when(store.claim(any(), any(), any(), anyLong(), any(), any(), any()))
        .thenReturn(row(Admission.READY));
    var result = service.receive(auth(), scope.spaceId(), op, new ByteArrayInputStream(bytes));
    assertEquals(OperationStatus.SUCCEEDED, result.status());
    assertNull(result.packageState());
    assertNull(result.catalogGeneration());
    verifyNoInteractions(objects);
    assertEmpty();
  }

  @Test
  void interruptedInputIsNotCompleted() {
    when(store.get(scope, op)).thenReturn(row(Admission.AWAITING));
    var broken =
        new InputStream() {
          public int read() throws IOException {
            throw new IOException("interrupted");
          }
        };
    assertEquals(
        "UPLOAD_INTERRUPTED",
        assertThrows(
                AdmissionException.class,
                () -> service.receive(auth(), scope.spaceId(), op, broken))
            .code());
    verify(store).failInput(scope, op, "UPLOAD_INTERRUPTED", AuditActor.user("alice"));
    verifyNoInteractions(objects);
    assertEmpty();
  }

  @Test
  void verifiedReadReleasesDurableUseOnClose() throws Exception {
    when(store.get(scope, op)).thenReturn(row(Admission.READY));
    when(store.acquire(
            eq(scope),
            eq(op),
            anyString(),
            anyString(),
            eq("RAW_MATERIAL_READ"),
            eq(AuditActor.user("alice"))))
        .thenReturn("use");
    when(objects.open("key", null))
        .thenReturn(new ObjectStore.Stored(new ByteArrayInputStream(bytes), 3, null, "etag"));
    try (var in = service.material(auth(), scope.spaceId(), op).source().open()) {
      assertArrayEquals(bytes, in.readAllBytes());
      verify(store, never()).release(any(), any(), any(), any());
    }
    verify(store).release(eq(scope), eq(op), anyString(), eq(AuditActor.user("alice")));
    assertEmpty();
  }

  @Test
  void corruptedReadNeverReturnsUnverifiedBytesAndReleasesUse() throws Exception {
    when(store.get(scope, op)).thenReturn(row(Admission.READY));
    when(store.acquire(
            eq(scope),
            eq(op),
            anyString(),
            anyString(),
            eq("RAW_MATERIAL_READ"),
            eq(AuditActor.user("alice"))))
        .thenReturn("use");
    when(objects.open("key", null))
        .thenReturn(
            new ObjectStore.Stored(new ByteArrayInputStream(new byte[] {9}), 1, null, "etag"));
    assertEquals(
        "MATERIAL_INTEGRITY",
        assertThrows(
                AdmissionException.class,
                () -> service.material(auth(), scope.spaceId(), op).source().open())
            .code());
    verify(store).release(eq(scope), eq(op), anyString(), eq(AuditActor.user("alice")));
    assertEmpty();
  }

  @Test
  void unauthorizedScopeCannotReachRepository() {
    assertThrows(
        AdmissionException.class,
        () -> service.query(auth(), IdentityContractTest.B.spaceId(), op));
    verifyNoInteractions(store, objects);
  }

  @Test
  void uncertainUseAcquisitionStillReleasesTheStableResponsibility() throws Exception {
    when(store.get(scope, op)).thenReturn(row(Admission.READY));
    when(store.acquire(eq(scope), eq(op), anyString(), anyString(), anyString(), any()))
        .thenThrow(new IllegalStateException("commit outcome unknown"));
    assertThrows(
        IllegalStateException.class,
        () -> service.material(auth(), scope.spaceId(), op).source().open());
    verify(store).release(eq(scope), eq(op), anyString(), eq(AuditActor.user("alice")));
    verifyNoInteractions(objects);
  }

  @Test
  void closeCanRetryAReleaseWhoseResultWasUnknown() throws Exception {
    when(store.get(scope, op)).thenReturn(row(Admission.READY));
    when(objects.open("key", null))
        .thenReturn(new ObjectStore.Stored(new ByteArrayInputStream(bytes), 3, null, "etag"));
    doThrow(new IllegalStateException("unknown release result"))
        .doNothing()
        .when(store)
        .release(any(), any(), any(), any());
    var stream = service.material(auth(), scope.spaceId(), op).source().open();
    assertThrows(IllegalStateException.class, stream::close);
    stream.close();
    stream.close();
    verify(store, times(2)).release(any(), any(), any(), any());
    assertEmpty();
  }

  private void assertEmpty() {
    try (var f = Files.list(temp)) {
      assertEquals(0, f.count());
    } catch (IOException e) {
      fail(e);
    }
  }
}
