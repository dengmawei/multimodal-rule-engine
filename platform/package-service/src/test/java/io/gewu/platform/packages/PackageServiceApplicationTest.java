package io.gewu.platform.packages;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.packages.bootstrap.PackageServiceApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.*;

class PackageServiceApplicationTest {
  @Test
  void startsIndependentAssemblyWithCloudVerifierAndNoPersistence() {
    SpringApplication app = new SpringApplication(PackageServiceApplication.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    try (var context = app.run("--spring.main.banner-mode=off")) {
      assertTrue(context.containsBean("compositeCompatibilityVerifier"));
      assertFalse(context.containsBean("dataSource"));
      assertEquals(
          "package-service", context.getEnvironment().getProperty("spring.application.name"));
    }
  }
}
