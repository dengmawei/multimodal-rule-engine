package io.gewu.platform.control.api;

import io.gewu.platform.control.application.PointLifecycle;
import io.gewu.platform.control.domain.PointRule.Intent;
import io.gewu.platform.control.application.SamplingLifecycle;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(path="/api/control/spaces/{space}", produces="application/json")
@ConditionalOnProperty(name="gewu.run-start.point-execution-owner", havingValue="worker")
@ConditionalOnProperty(name="gewu.run-start.point-lifecycle-enabled", havingValue="true")
public final class SamplingLifecycleController extends RuleCommands {
  private final SamplingLifecycle lifecycle;

  public SamplingLifecycleController(SamplingLifecycle lifecycle) { this.lifecycle = lifecycle; }

  @Override Map<String,Object> versions(String bearer, String space, String graph) {
    return lifecycle.versions(bearer, space, graph);
  }

  @Override PointLifecycle.Receipt query(String bearer, String space, String id, String operation, String graph) {
    return lifecycle.query(bearer, space, id, operation, graph);
  }

  @Override PointLifecycle.Receipt submit(String bearer, String space, Intent intent, long retryUntil) {
    return lifecycle.submit(bearer, space, intent, retryUntil);
  }
}
