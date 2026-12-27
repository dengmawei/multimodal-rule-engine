package io.gewu.platform.control.api;

import io.gewu.platform.control.application.PointLifecycle;
import io.gewu.platform.control.domain.PointRule.Intent;
import io.gewu.platform.control.application.SamplingLifecycle;
import io.gewu.platform.control.application.SamplingRuntimePlanner;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.OperatorPlanAdmission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import static io.gewu.platform.control.api.RunStartController.*;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(path="/api/control/spaces/{space}", produces="application/json")
@ConditionalOnProperty(name="gewu.run-start.point-execution-owner", havingValue="worker")
@ConditionalOnProperty(name="gewu.run-start.point-lifecycle-enabled", havingValue="true")
public final class SamplingLifecycleController extends RuleCommands {
  private final SamplingLifecycle lifecycle;
  private final SamplingRuntimePlanner planner;

  public SamplingLifecycleController(SamplingLifecycle lifecycle) { this(lifecycle, null); }

  @org.springframework.beans.factory.annotation.Autowired
  public SamplingLifecycleController(SamplingLifecycle lifecycle, SamplingRuntimePlanner planner) {
    this.lifecycle = lifecycle;
    this.planner = planner;
  }

  @GetMapping("/point-rules/{graph}/runtime-plan")
  public ResponseEntity<?> plan(@PathVariable String space, @PathVariable String graph, HttpServletRequest request)
      throws java.io.IOException {
    String bearer = caller(space, request);
    empty(request);
    if (planner == null) throw new RunStartException("SAMPLING_CAPACITY_REQUIRED", 409);
    try {
      return ResponseEntity.ok().header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff")
          .body(planner.inspect(bearer, space, identity(graph)));
    } catch (OperatorPlanAdmission.Rejected invalid) {
      throw new RunStartException(invalid.getMessage(), 409);
    }
  }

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
