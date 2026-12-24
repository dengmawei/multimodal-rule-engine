package io.gewu.platform.control.api;

import io.gewu.platform.control.application.PointLifecycle;
import io.gewu.platform.control.domain.PointRule.Intent;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(path="/api/control/spaces/{space}", produces="application/json")
@ConditionalOnProperty(name="gewu.run-start.point-execution-owner", havingValue="control")
@ConditionalOnProperty(name="gewu.run-start.point-lifecycle-enabled", havingValue="true")
public final class PointLifecycleController extends RuleCommands {
  private final PointLifecycle lifecycle;

  public PointLifecycleController(PointLifecycle lifecycle) { this.lifecycle = lifecycle; }

  @Override Map<String,Object> versions(String bearer, String space, String graph) {
    return lifecycle.versions(bearer, space, graph);
  }

  @Override PointLifecycle.Receipt query(String bearer, String space, String id, String operation, String graph) {
    return lifecycle.query(bearer, space, id, operation, graph);
  }

  @Override PointLifecycle.Receipt submit(String bearer, String space, Intent intent, long retryUntil) {
    if (retryUntil != 0) throw new IllegalArgumentException();
    return lifecycle.submit(bearer, space, intent);
  }
}
