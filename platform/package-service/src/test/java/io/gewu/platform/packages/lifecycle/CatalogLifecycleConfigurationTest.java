package io.gewu.platform.packages.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.packages.lifecycle.config.CatalogLifecycleConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class CatalogLifecycleConfigurationTest {
  @Test void lifecycleAssemblyRequiresExistingAdmissionAndInstallation() {
    assertThrows(IllegalStateException.class,()->new CatalogLifecycleConfiguration(new MockEnvironment()));
    assertThrows(IllegalStateException.class,()->new CatalogLifecycleConfiguration(new MockEnvironment().withProperty("gewu.t05.enabled","true")));
    assertDoesNotThrow(()->new CatalogLifecycleConfiguration(new MockEnvironment().withProperty("gewu.t05.enabled","true").withProperty("gewu.t02.enabled","true")));
  }
}
