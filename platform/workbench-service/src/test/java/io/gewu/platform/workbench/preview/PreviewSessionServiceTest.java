package io.gewu.platform.workbench.preview;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.workbench.preview.application.*;
import io.gewu.platform.workbench.preview.domain.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Use-case sequencing only. Persistence and external acknowledgements need their own evidence. */
class PreviewSessionServiceTest {
  final PackagePreviewClient remote = mock(PackagePreviewClient.class);
  final PreviewSessionStore store = mock(PreviewSessionStore.class);
  final Clock clock = Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC);
  final PreviewIdentity identity = new PreviewIdentity("tenant","org","space","user","workbench",10000,false);
  final String digest = PackageDigest.ofBytes(new byte[]{1}).value();
  final PreviewSession row = PreviewSession.proposed(identity,"request",digest,1,5000);
  final PreviewSessionService service = new PreviewSessionService(store,remote,clock,Duration.ofSeconds(4));
  PackagePreviewClient.Grant grant() {
    return new PackagePreviewClient.Grant(row.grantId(),row.spaceId(),row.sessionId(),row.pageInstanceId(),row.digest(),4500,false,"ACTIVE","READY","A".repeat(43));
  }
  PreviewSession phase(String phase) {
    return new PreviewSession(row.sessionId(),row.tenantId(),row.orgId(),row.spaceId(),row.actorId(),row.serviceActor(),row.requestId(),
        row.grantId(),row.pageInstanceId(),row.nodeId(),row.digest(),row.catalogGeneration(),row.deadlineMillis(),false,phase,1,
        phase.equals("CLOSING") ? "USER_CLOSED" : null,null);
  }
  PreviewConfigCheck check(String page,String node) {
    return new PreviewConfigCheck("check",page,node,digest,"9007199254740993","0","{\"count\":2}");
  }
  @Test void configurationChecksRequireOwnActiveBindingAndDoNotWriteConfiguration() {
    var request=check(row.pageInstanceId(),row.nodeId());
    when(remote.authorize("user-bearer","space")).thenReturn(identity);
    when(store.get(identity,row.sessionId())).thenReturn(phase("ACTIVE"));
    when(remote.validateConfiguration(eq("user-bearer"),any(),eq(request))).thenReturn(Map.of("status","VALID"));
    assertEquals("VALID",service.validateConfiguration("user-bearer","space",row.sessionId(),request).get("status"));
    assertThrows(PreviewException.class,()->service.validateConfiguration("user-bearer","space",row.sessionId(),check("old-page",row.nodeId())));
    assertThrows(PreviewException.class,()->service.validateConfiguration("user-bearer","space",row.sessionId(),check(row.pageInstanceId(),"other-node")));
    verify(remote,times(1)).validateConfiguration(any(),any(),any());
    verify(store,never()).activate(any(),any(),any());verify(store,never()).begin(any());
  }
  @Test void closeOrExpiryDuringConfigurationCheckDiscardsResultAndUnknownIsNotValid() {
    var request=check(row.pageInstanceId(),row.nodeId());
    when(remote.authorize("user-bearer","space")).thenReturn(identity);
    when(store.get(identity,row.sessionId())).thenReturn(phase("ACTIVE"),phase("CLOSING"));
    when(remote.validateConfiguration(any(),any(),any())).thenReturn(Map.of("status","VALID"));
    var error=assertThrows(PreviewException.class,()->service.validateConfiguration("user-bearer","space",row.sessionId(),request));
    assertEquals("SESSION_NOT_ACTIVE",error.code());
    when(store.get(identity,row.sessionId())).thenReturn(phase("ACTIVE"));
    doThrow(new PreviewException("PACKAGE_RESULT_UNKNOWN",503)).when(remote).validateConfiguration(any(),any(),any());
    assertEquals("PACKAGE_RESULT_UNKNOWN",assertThrows(PreviewException.class,()->service.validateConfiguration("user-bearer","space",row.sessionId(),request)).code());
  }
  @Test void identityFailureDoesNotPersistOrCallOpen() {
    when(remote.authorize("user-bearer","space")).thenThrow(new PreviewException("UNAUTHENTICATED",401));
    assertThrows(PreviewException.class, () -> service.create("user-bearer","space","request",digest,1));
    verifyNoInteractions(store); verify(remote,never()).open(any(),any());
  }
  @Test void durableAcceptancePrecedesRemoteOpenAndUnknownResultRemainsQueryable() {
    when(remote.authorize("user-bearer","space")).thenReturn(identity);
    when(store.begin(any())).thenReturn(row);
    when(remote.open("user-bearer",row)).thenThrow(new PreviewException("PACKAGE_RESULT_UNKNOWN",503));
    var result = service.create("user-bearer","space","request",digest,1);
    assertEquals("PREPARING",result.session().phase()); assertNull(result.grant());
    var order = inOrder(remote,store);
    order.verify(remote).authorize("user-bearer","space"); order.verify(store).begin(any()); order.verify(remote).open("user-bearer",row);
    verify(store,never()).activate(any(),any(),any());
  }
  @Test void lateRemoteSuccessDoesNotExposeCredentialAfterClosingWon() {
    when(remote.authorize("user-bearer","space")).thenReturn(identity);
    when(store.begin(any())).thenReturn(row); when(remote.open("user-bearer",row)).thenReturn(grant());
    when(store.activate(eq(row.sessionId()),eq("workbench"),any())).thenReturn(phase("CLOSING"));
    var result = service.create("user-bearer","space","request",digest,1);
    assertEquals("CLOSING",result.session().phase()); assertNull(result.grant());
  }
  @Test void wrongRemoteBindingCannotActivateLocalSession() {
    when(remote.authorize("user-bearer","space")).thenReturn(identity); when(store.begin(any())).thenReturn(row);
    when(remote.open("user-bearer",row)).thenReturn(new PackagePreviewClient.Grant("other",row.spaceId(),row.sessionId(),row.pageInstanceId(),digest,4500,false,"ACTIVE","READY","A".repeat(43)));
    assertThrows(PreviewException.class, () -> service.create("user-bearer","space","request",digest,1));
    verify(store,never()).activate(any(),any(),any());
  }
  @Test void closingReconcilesWithoutUserBearerAndRequiresActualCompleteReceipt() {
    var closing = phase("CLOSING");
    when(remote.serviceActor()).thenReturn("workbench");
    when(store.candidates("workbench",1000,null,32)).thenReturn(List.of(closing));
    when(remote.close(closing)).thenReturn(new PreviewSessionStore.CloseProof(row.grantId(),"REVOKED",true));
    var driver = new PreviewSessionReconciler(store,remote,clock,32);
    driver.tick(); verify(store,never()).closed(any(),any(),any());
    when(store.candidates("workbench",1000,row.sessionId(),32)).thenReturn(List.of()); driver.tick();
    var proof = new PreviewSessionStore.CloseProof(row.grantId(),"RELEASED",false);
    when(remote.close(closing)).thenReturn(proof); when(store.closed(row.sessionId(),"workbench",proof)).thenReturn(phase("CLOSED"));
    driver.tick(); verify(store).closed(row.sessionId(),"workbench",proof);
    verify(remote,never()).authorize(any(),any()); verify(remote,never()).open(any(),any());
  }
  @Test void slowRemoteOpenCannotExposeCredentialBeyondLocalDeadline() {
    var millis=new java.util.concurrent.atomic.AtomicLong(1000);
    Clock changing=new Clock() {
      public ZoneId getZone() { return ZoneOffset.UTC; }
      public Clock withZone(ZoneId zone) { return this; }
      public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    };
    var useCase=new PreviewSessionService(store,remote,changing,Duration.ofSeconds(4));
    when(remote.authorize("user-bearer","space")).thenReturn(identity); when(store.begin(any())).thenReturn(row);
    when(remote.open("user-bearer",row)).thenAnswer(call -> {
      millis.set(6000);
      return new PackagePreviewClient.Grant(row.grantId(),row.spaceId(),row.sessionId(),row.pageInstanceId(),digest,9000,false,"ACTIVE","READY","A".repeat(43));
    });
    when(store.activate(eq(row.sessionId()),any(),any())).thenReturn(phase("ACTIVE"));
    when(store.requestClose(row.sessionId(),"workbench","EXPIRED")).thenReturn(phase("CLOSING"));
    var view=useCase.create("user-bearer","space","request",digest,1);
    assertEquals("CLOSING",view.session().phase()); assertNull(view.grant());
  }
}
