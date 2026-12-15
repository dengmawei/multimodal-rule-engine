package io.gewu.platform.packages.installation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.application.*;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Scheduling tests only; mocks do not provide installation or persistence evidence. */
class InstallationDriverTest {
  @Test
  void blockedOperationDoesNotStarveFollowingRowsAndCursorWraps() throws Exception {
    var store = mock(InstallationStore.class);
    var coordinator = mock(InstallationCoordinator.class);
    var fixture = new RegistrationEvidenceTest();
    var binding = new ValidationBinding(fixture.digest, fixture.digest, fixture.digest);
    when(coordinator.binding()).thenReturn(binding);
    var host = mock(HostWorkspace.class);
    when(host.hostId()).thenReturn("host");
    when(host.fingerprint()).thenReturn(fixture.digest);
    var a = new InstallationStore.Candidate("tenant", "org", "a");
    var b = new InstallationStore.Candidate("tenant", "org", "b");
    when(store.candidates("host", fixture.digest, binding, null, 2)).thenReturn(List.of(a, b));
    when(store.candidates("host", fixture.digest, binding, "b", 2)).thenReturn(List.of());
    when(coordinator.advance(new Scope("tenant", "org"), "a"))
        .thenThrow(new IOException("ENTRY_START_OUTCOME_UNKNOWN"));
    when(coordinator.advance(new Scope("tenant", "org"), "b"))
        .thenReturn(new InstallationCoordinator.Progress(null, false, "ENTRY_RUNNING"));
    var driver = new InstallationDriver(store, coordinator, host, 2);
    var first = driver.tick();
    assertEquals(2, first.size());
    assertEquals("ENTRY_START_OUTCOME_UNKNOWN", first.get(0).reason());
    assertEquals("ENTRY_RUNNING", first.get(1).reason());
    assertTrue(driver.tick().isEmpty());
    assertEquals(2, driver.tick().size());
    verify(coordinator, times(2)).advance(new Scope("tenant", "org"), "b");
  }
}
