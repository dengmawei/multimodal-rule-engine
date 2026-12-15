package io.gewu.platform.verification;

import org.junit.jupiter.api.Test;

/**
 * Full real installation acceptance. Requires prepared platform schema and explicit private config.
 */
class B1ApplicationsIT {
  @Test
  void twoIndependentServicesInstallAndQueryOriginalResultsAfterBothRestart() throws Exception {
    new NacosApplicationsIT().runScenario(true);
  }
}
