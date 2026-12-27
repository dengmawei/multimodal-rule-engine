package io.gewu.platform.workbench.preview.persistence;

import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.GraphDraftMapper;
import io.gewu.platform.workbench.preview.trial.IsolatedTrials.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Clock;

public record MyBatisTrialStore(GraphDraftMapper drafts, GraphIsolatedTrialMapper trials,
                                TransactionTemplate transaction, Clock clock) implements Store {
  private static Evidence read(String json) {
    return json == null ? null : GraphDocuments.decode(json, Evidence.class);
  }

  public String revision(GraphActor actor, String graph) { return drafts.graphRevision(actor, graph, false); }
  public Evidence find(GraphActor actor, String id) { return read(trials.byRequest(actor, id, false)); }
  public Evidence report(GraphActor actor, String id) { return read(trials.byReport(actor, id)); }

  /** 先锁图头，随后由唯一键裁决同号并发。重复提交只读首个已提交结果，绝不覆盖报告。 */
  public Evidence record(GraphActor actor, Evidence evidence) {
    var report = evidence.report();
    var request = report.trial().request();
    var graph = request.base();
    var document = GraphDocuments.write(evidence);
    GraphDocuments.read(document);
    return transaction.execute(status -> {
      var revision = drafts.graphRevision(actor, graph.graphId(), true);
      if (clock.millis() >= actor.validUntilMillis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED", 401);
      if (!graph.graphRevision().equals(revision)) throw new GraphException("GRAPH_REVISION_CONFLICT", 409);

      trials.record(actor, request.requestId(), report.reportId(), document);
      var saved = read(trials.byRequest(actor, request.requestId(), true));
      if (saved == null) throw new GraphException("TRIAL_RESULT_UNKNOWN", 503);
      return saved;
    });
  }
}
