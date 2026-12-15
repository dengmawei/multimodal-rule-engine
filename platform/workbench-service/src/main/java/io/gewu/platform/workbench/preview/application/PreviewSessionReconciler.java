package io.gewu.platform.workbench.preview.application;

import io.gewu.platform.workbench.preview.domain.*;
import java.time.Clock;
import java.util.*;

/** Durable CLOSING rows are the outbox; cursor is only a bounded scan optimization. */
public final class PreviewSessionReconciler {
  public record Observation(String sessionId, String phase, String code) {}
  private final PreviewSessionStore store;
  private final PackagePreviewClient remote;
  private final Clock clock;
  private final int batch;
  private String after;
  public PreviewSessionReconciler(PreviewSessionStore store, PackagePreviewClient remote, Clock clock, int batch) {
    this.store=store; this.remote=remote; this.clock=clock; this.batch=batch;
    if (batch<1 || batch>256) throw new IllegalArgumentException("bounded session batch required");
  }
  /** 有界扫描持久关闭和过期待办；单条失败不能阻断其他会话，服务重启后仍从权威记录接续。 */
  public synchronized List<Observation> tick() {
    String actor=remote.serviceActor();
    var rows=store.candidates(actor,clock.millis(),after,batch);
    if (rows.isEmpty()) { after=null; return List.of(); }
    var observations=new ArrayList<Observation>();
    for (var row : rows) {
      after=row.sessionId();
      try {
        if (!row.serviceActor().equals(actor)) throw new PreviewException("SESSION_HOLDER_MISMATCH",403);
        var closing=row;
        if (!closing.phase().equals("CLOSING")) {
          if (clock.millis()<closing.deadlineMillis()) continue;
          closing=store.requestClose(row.sessionId(),actor,"EXPIRED");
        }
        var proof=remote.close(closing);
        if (proof.resourceReadsPending()) observations.add(new Observation(row.sessionId(),"CLOSING","RESOURCE_READ_ACTIVE"));
        else {
          var done=store.closed(row.sessionId(),actor,proof);
          observations.add(new Observation(done.sessionId(),done.phase(),"CLOSE_CONFIRMED"));
        }
      } catch (RuntimeException unknown) {
        observations.add(new Observation(row.sessionId(),"UNKNOWN",unknown instanceof PreviewException p ? p.code() : "SESSION_CLOSE_UNKNOWN"));
      }
    }
    return List.copyOf(observations);
  }
}
