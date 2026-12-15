package io.gewu.platform.packages.installation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.packages.installation.config.InstallationConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class InstallationConfigurationTest {
  @Test
  void refusesImplicitProductionIdentityOrMissingAdmissionBoundary() {
    assertThrows(
        IllegalStateException.class, () -> new InstallationConfiguration(new MockEnvironment()));
    var env = new MockEnvironment();
    env.setActiveProfiles("t02-isolated-test");
    assertThrows(IllegalStateException.class, () -> new InstallationConfiguration(env));
  }
}
