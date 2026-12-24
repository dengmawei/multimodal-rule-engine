package io.gewu.platform.control.config;

import io.gewu.platform.control.api.PointLifecycleController;
import io.gewu.platform.control.application.PointLifecycle;
import io.gewu.platform.control.application.PointSessions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PointExecutionOwnerTest {
  private final ApplicationContextRunner context = new ApplicationContextRunner()
      .withUserConfiguration(PointLifecycleController.class)
      .withPropertyValues("gewu.run-start.point-lifecycle-enabled=true");

  @Test void workerOutageOrMissingOwnershipNeverStartsLegacyRecovery() {
    for (var value : new String[]{"worker", "unknown", "", null}) {
      var runner = context.withUserConfiguration(PointLifecycleConfiguration.class);
      if (value != null) runner = runner.withPropertyValues("gewu.run-start.point-execution-owner=" + value);
      runner.run(app -> assertThat(app).hasNotFailed().doesNotHaveBean(PointLifecycleController.class)
          .doesNotHaveBean(PointSessions.class).doesNotHaveBean(PointLifecycleConfiguration.class)
          .doesNotHaveBean("pointDriver"));
    }
  }

  @Test void legacyCommandsRequireBothSwitches() {
    var legacy = context.withPropertyValues("gewu.run-start.point-execution-owner=control")
        .withBean(PointLifecycle.class, () -> mock(PointLifecycle.class));
    legacy.run(app -> assertThat(app).hasSingleBean(PointLifecycleController.class));
    legacy.withPropertyValues("gewu.run-start.point-lifecycle-enabled=false")
        .run(app -> assertThat(app).doesNotHaveBean(PointLifecycleController.class));
  }
}
