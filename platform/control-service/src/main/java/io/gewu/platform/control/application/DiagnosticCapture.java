package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.application.PointRunObservations.Scope;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.plan.SamplingTrial;
import java.util.*;
import java.util.function.*;

/** 控制服务只保存短窗口的身份、截止时刻与已发位置。样本按次读取，不保留输入、令牌或 Worker 资源。 */
public final class DiagnosticCapture {
  public record Target(String operationId, String graphId, String runScope, String version, String ownerEpoch,
                       String groupId, String nodeId, String eventId) {
    public Target {
      List.of(operationId, graphId, runScope, version, groupId, nodeId, eventId).forEach(Identity::new);
      new Revision(ownerEpoch);
    }
  }
  public record Request(Target target, String windowId, boolean stop) {}
  public record Sample(String position, SamplingTrial.Row row) {}
  public record Reply(String windowId, String reason, Sample sample) {}
  private record Owner(Scope scope, String actor, Target target) {}
  private static final class Window {
    final Owner owner;
    final long started;
    int count;
    long last;
    Window(Owner owner, long started) { this.owner = owner; this.started = started; }
  }

  private final Map<String,Window> windows = new HashMap<>();
  private final BiFunction<String,String,SampleResultPolicy.Reader> authorize;
  private final SampleResultPolicy fields;
  private final LongSupplier nanos;

  public DiagnosticCapture(BiFunction<String,String,SampleResultPolicy.Reader> authorize,
                           SampleResultPolicy fields, LongSupplier nanos) {
    this.authorize = authorize;
    this.fields = fields;
    this.nanos = nanos;
  }

  boolean allowed(String bearer, Viewer viewer) {
    if (!fields.trialInputAllowed()) return false;
    try {
      var reader = authorize.apply(bearer, viewer.spaceId());
      long now = System.currentTimeMillis();
      return viewer.validUntilMillis() > now && reader.validUntilMillis() > now
          && viewer.actorId().equals(reader.actorId()) && viewer.serviceActor().equals(reader.serviceActor())
          && viewer.tenantId().equals(reader.tenantId()) && viewer.orgId().equals(reader.orgId())
          && viewer.spaceId().equals(reader.spaceId());
    } catch (RunStartException | SecurityException denied) {
      return false;
    }
  }

  private boolean expired(Window window) {
    return nanos.getAsLong() - window.started >= 15_000_000_000L;
  }

  private synchronized Window acquire(String id, Owner owner, boolean start) {
    if (start) {
      windows.values().removeIf(this::expired);
      if (windows.size() >= 128 || windows.values().stream().anyMatch(w -> w.owner.equals(owner)))
        throw new RunStartException("CAPTURE_LIMIT", 429);
      windows.put(id, new Window(owner, nanos.getAsLong()));
    }
    var window = windows.get(id);
    if (window != null && !window.owner.equals(owner)) throw PointRunObservations.missing();
    return window;
  }

  private synchronized Reply finish(String id, String reason, Sample sample) {
    windows.remove(id);
    return new Reply(id, reason, sample);
  }

  Reply poll(String bearer, Viewer viewer, Scope scope, Request request, Supplier<Sample> read) {
    boolean start = request.windowId() == null;
    var id = start ? UUID.randomUUID().toString() : new Identity(request.windowId()).value();
    var owner = new Owner(scope, viewer.actorId(), request.target());
    if (start && request.stop()) throw new RunStartException("INVALID_CAPTURE", 400);
    var window = acquire(id, owner, start);
    if (window == null) return new Reply(id, "EXPIRED", null);
    if (request.stop()) return finish(id, "STOPPED", null);

    // 同窗口串行发放，停止无需等待远程读取。慢请求返回后若已撤权、超时或停止，丢弃正文。
    synchronized (window) {
      try {
        if (expired(window)) return finish(id, "EXPIRED", null);
        if (!allowed(bearer, viewer)) return finish(id, "REVOKED", null);
        synchronized (this) {
          if (windows.get(id) != window) return new Reply(id, "STOPPED", null);
          if (expired(window)) return finish(id, "EXPIRED", null);
        }
        var sample = read.get();
        sample.row().values().keySet().forEach(fields::requireField);
        if (!allowed(bearer, viewer)) return finish(id, "REVOKED", null);

        synchronized (this) {
          if (windows.get(id) != window) return new Reply(id, "STOPPED", null);
          if (expired(window)) return finish(id, "EXPIRED", null);
          long position = Long.parseLong(sample.position());
          if (position < window.last) return finish(id, "CHANGED", null);
          if (position == window.last) return new Reply(id, "ACTIVE", null);
          window.last = position;
          if (++window.count == 8) return finish(id, "LIMIT", sample);
          return new Reply(id, "ACTIVE", sample);
        }
      } catch (RunStartException failure) {
        return finish(id, switch (failure.status()) {
          case 401, 403 -> "REVOKED";
          case 404, 409 -> "CHANGED";
          default -> "UNAVAILABLE";
        }, null);
      } catch (RuntimeException failure) {
        return finish(id, "UNAVAILABLE", null);
      }
    }
  }
}
