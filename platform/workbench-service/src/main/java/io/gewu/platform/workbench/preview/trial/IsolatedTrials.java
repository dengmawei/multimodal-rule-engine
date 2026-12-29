package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.WorkbenchMessages.*;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.Semaphore;
import static io.gewu.platform.workbench.preview.trial.TrialPlan.require;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 原请求先查证，试算与外部只读核验不占图锁。只有完整证据可以进入工作台的短事务。 */
public final class IsolatedTrials {
  public record Evidence(Report report, TrialPlan.Impact impact, TrialReplay.Result output, String scriptDigest) {}
  public interface Store {
    Evidence find(GraphActor actor, String requestId);
    Evidence report(GraphActor actor, String reportId);
    String revision(GraphActor actor, String graph);
    Evidence record(GraphActor actor, Evidence evidence);
  }
  /** 由控制侧接线提供本次重新核验的证明。缺席或版本不符一律不能复用。 */
  @FunctionalInterface
  public interface TargetChecks {
    TargetReview verify(GraphActor actor, PlanRef candidate, String bindingRevision);
  }

  private final HttpPackageGraphClient permissions;
  private final TrialCatalog catalog;
  private final Store store;
  private final Optional<TargetChecks> checks;
  private final Clock clock;
  private final Semaphore slots = new Semaphore(2);

  public IsolatedTrials(HttpPackageGraphClient permissions, TrialCatalog catalog, Store store, Clock clock) {
    this(permissions, catalog, store, clock, Optional.empty());
  }

  public IsolatedTrials(HttpPackageGraphClient permissions, TrialCatalog catalog, Store store, Clock clock,
                        Optional<TargetChecks> checks) {
    this.permissions = permissions;
    this.catalog = catalog;
    this.store = store;
    this.clock = clock;
    this.checks = checks;
  }

  private GraphActor authorize(String bearer, String space) {
    var actor = permissions.authorizeDebug(bearer, space, true);
    if (!space.equals(actor.spaceId())) throw new GraphException("ACCESS_DENIED", 403);
    valid(actor);
    return actor;
  }

  private void valid(GraphActor actor) {
    if (actor.validUntilMillis() <= clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED", 401);
  }

  private Evidence original(Trial trial, Evidence existing) {
    require(existing.report().trial().equals(trial), "REQUEST_CONFLICT");
    return existing;
  }

  public Report run(String bearer, String space, String graph, Trial trial) throws IOException {
    var actor = authorize(bearer, space);
    var ref = trial.plan().graph();
    require(ref.graphId().equals(graph) && ref.spaceId().equals(space), "TRIAL_GRAPH_MISMATCH");
    var existing = store.find(actor, trial.request().requestId());
    if (existing != null) {
      var accepted = original(trial, existing);
      catalog.recheckDelivery(bearer, actor, accepted);
      valid(actor);
      return accepted.report();
    }

    if (!slots.tryAcquire()) throw new GraphException("TRIAL_BUSY", 429);
    try {
      var candidate = catalog.current(bearer, actor, ref);
      require(candidate.plan().ref().equals(trial.plan()), "TRIAL_PLAN_MISMATCH");
      var script = candidate.script(trial);
      var output = catalog.execute(candidate.plan(), script);
      var digest = PackageDigest.ofBytes(GraphDocuments.write(script).getBytes(UTF_8));
      var result = PackageDigest.ofBytes(GraphDocuments.write(output).getBytes(UTF_8));
      var report = new Report(trial, UUID.randomUUID().toString(), result.value(), "COMPLETED".equals(output.status()));

      valid(actor);
      var saved = store.record(actor, new Evidence(report, candidate.impact(), output, digest.value()));
      return original(trial, saved).report();
    } finally {
      slots.release();
    }
  }

  public record Detail(Report report, TrialReplay.Result output, String scriptDigest, boolean stale) {}

  public Detail lookup(String bearer, String space, String requestId) {
    var actor = authorize(bearer, space);
    var evidence = store.find(actor, new Identity(requestId).value());
    if (evidence == null) throw new GraphException("TRIAL_NOT_FOUND", 404);
    catalog.recheckDelivery(bearer, actor, evidence);
    var graph = evidence.report().trial().plan().graph();
    var revision = store.revision(actor, graph.graphId());
    if (revision == null) throw new GraphException("TRIAL_NOT_FOUND", 404);

    valid(actor);
    return new Detail(evidence.report(), evidence.output(), evidence.scriptDigest(),
        !graph.graphRevision().equals(revision));
  }

  public Plan plan(String bearer, String space, GraphRef graph) throws IOException {
    var actor = authorize(bearer, space);
    var plan = catalog.current(bearer, actor, graph).plan();
    valid(actor);
    return plan.preview();
  }

  public Review review(String bearer, String space, String graph, PlanRef candidate, String reportId) throws IOException {
    var actor = authorize(bearer, space);
    require(candidate.graph().graphId().equals(graph) && candidate.graph().spaceId().equals(space), "TRIAL_GRAPH_MISMATCH");
    var now = catalog.current(bearer, actor, candidate.graph());
    require(candidate.equals(now.plan().ref()), "TRIAL_PLAN_MISMATCH");
    var prior = reportId == null ? null : store.report(actor, new Identity(reportId).value());
    if (reportId != null && (prior == null || !prior.report().trial().plan().graph().graphId().equals(graph)))
      throw new GraphException("TRIAL_NOT_FOUND", 404);

    TargetReview proof = null;
    if (prior != null && !prior.impact().target().equals(now.impact().target()) && checks.isPresent()) {
      proof = checks.get().verify(actor, candidate, now.impact().target());
      require(proof != null && proof.bindingRevision().equals(now.impact().target()), "TRIAL_TARGET_MISMATCH");
    }
    valid(actor);
    require(candidate.graph().graphRevision().equals(store.revision(actor, graph)), "GRAPH_REVISION_CONFLICT");
    if (prior == null)
      return new Review(candidate, null, List.of(Change.FIRST_RELEASE), null, Decision.RETRIAL, "首次发布须完成候选计划试算。");
    var review = compare(candidate, prior, now.impact(), proof);
    if (review.decision() != Decision.RETRIAL) {
      var script = now.script(prior.report().trial());
      var digest = PackageDigest.ofBytes(GraphDocuments.write(script).getBytes(UTF_8));
      require(digest.value().equals(prior.scriptDigest()), "TRIAL_SCRIPT_CHANGED");
    }
    return review;
  }

  /** 旧证据只说明计算。没有控制侧目标复核证明时，不能用另一次试算推定写权。 */
  static Review compare(PlanRef candidate, Evidence prior, TrialPlan.Impact next, TargetReview proof) {
    var old = prior.impact();
    var changes = new ArrayList<Change>();
    if (!old.inputs().equals(next.inputs())) changes.add(Change.INPUT_SCOPE);
    if (!old.time().equals(next.time())) changes.add(Change.TIME_POLICY);
    if (!old.formula().equals(next.formula())) changes.add(Change.FORMULA);
    if (!old.alarm().equals(next.alarm())) changes.add(Change.ALARM_STATE);
    if (!old.layout().equals(next.layout())) changes.add(Change.LAYOUT);
    if (!old.description().equals(next.description())) changes.add(Change.DESCRIPTION);
    TargetReview target = null;
    if (!old.target().equals(next.target())) {
      changes.add(Change.TARGET);
      target = proof == null ? new TargetReview(next.target(), false, false, false, false) : proof;
    }

    if (changes.isEmpty()) throw new GraphException("TRIAL_NO_PLAN_DIFFERENCE", 409);
    boolean keep = changes.stream().allMatch(c -> c == Change.LAYOUT || c == Change.DESCRIPTION);
    if (keep && !prior.report().passed()) throw new GraphException("TRIAL_PASS_REQUIRED", 409);
    boolean verified = target != null && target.mappingValid() && target.writeAllowed()
        && target.pathChecked() && target.capable();
    boolean reuse = verified && changes.equals(List.of(Change.TARGET)) && prior.report().passed();
    Decision decision = keep ? Decision.KEEP : reuse ? Decision.REUSE : Decision.RETRIAL;
    String reason = switch (decision) {
      case KEEP -> "仅布局或说明变化，保留原计算证据。";
      case REUSE -> "仅目标变化且四项复核通过，可复用原计算证据。发布须重新验权。";
      case RETRIAL -> target != null && !verified ? "目标复核未通过，试算不能替代写权检查。"
          : "须对候选计划重新试算。";
    };
    return new Review(candidate, prior.report().reportId(), changes, target, decision, reason);
  }
}
