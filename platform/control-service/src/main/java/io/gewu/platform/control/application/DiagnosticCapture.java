package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.application.PointRunObservations.Scope;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.plan.SamplingTrial;
import java.nio.charset.StandardCharsets;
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
    final PackageDigest session;
    long validUntil;
    int count;
    long last;
    Window(Owner owner, long started, PackageDigest session, long validUntil) {
      this.owner = owner;
      this.started = started;
      this.session = session;
      this.validUntil = validUntil;
    }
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
    return authorizedUntil(bearer, viewer) > System.currentTimeMillis();
  }

  void requireField(String role) { fields.requireField(role); }

  private long authorizedUntil(String bearer, Viewer viewer) {
    if (!fields.trialInputAllowed()) return 0;
    try {
      var reader = authorize.apply(bearer, viewer.spaceId());
      if (!viewer.actorId().equals(reader.actorId()) || !viewer.serviceActor().equals(reader.serviceActor())
          || !viewer.tenantId().equals(reader.tenantId()) || !viewer.orgId().equals(reader.orgId())
          || !viewer.spaceId().equals(reader.spaceId())) return 0;
      return Math.min(reader.validUntilMillis(), viewer.validUntilMillis());
    } catch (RunStartException | SecurityException denied) {
      return 0;
    }
  }

  private boolean expired(Window window) {
    return nanos.getAsLong() - window.started >= 15_000_000_000L
        || System.currentTimeMillis() >= window.validUntil;
  }

  // 仅用会话摘要比对同一凭据，令牌轮换后需显式新开窗口。摘要不写入响应和日志。
  private static PackageDigest session(String bearer) {
    return PackageDigest.ofBytes(bearer.getBytes(StandardCharsets.UTF_8));
  }

  synchronized void revoke(String bearer, String space, Request request) {
    var window = windows.get(request.windowId());
    if (window != null && window.session.equals(session(bearer))
        && window.owner.scope.space().equals(space) && window.owner.target.equals(request.target()))
      windows.remove(request.windowId());
  }

  /** 换主或释放原登记时，已开始的取样不能沿用新宿主。 */
  synchronized void invalidate(Scope scope, String runId) {
    windows.values().removeIf(w -> w.owner.scope.equals(scope) && w.owner.target.operationId().equals(runId));
  }

  private synchronized Window acquire(String id, Owner owner, boolean start, String bearer, long validUntil) {
    if (start) {
      windows.values().removeIf(this::expired);
      if (windows.size() >= 128 || windows.values().stream().anyMatch(w -> w.owner.equals(owner)))
        throw new RunStartException("CAPTURE_LIMIT", 429);
      windows.put(id, new Window(owner, nanos.getAsLong(), session(bearer), validUntil));
    }
    var window = windows.get(id);
    if (window != null && (!window.owner.equals(owner) || !window.session.equals(session(bearer))))
      throw PointRunObservations.missing();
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
    var window = acquire(id, owner, start, bearer, viewer.validUntilMillis());
    if (window == null) return new Reply(id, "EXPIRED", null);
    if (request.stop()) return finish(id, "STOPPED", null);

    // 同窗口串行发放，停止无需等待远程读取。慢请求返回后若已撤权、超时或停止，丢弃正文。
    synchronized (window) {
      try {
        if (expired(window)) return finish(id, "EXPIRED", null);
        long until = authorizedUntil(bearer, viewer);
        if (until <= System.currentTimeMillis()) return finish(id, "REVOKED", null);
        synchronized (this) {
          if (windows.get(id) != window) return new Reply(id, "STOPPED", null);
          window.validUntil = Math.min(window.validUntil, until);
          if (expired(window)) return finish(id, "EXPIRED", null);
        }
        var sample = read.get();
        sample.row().values().keySet().forEach(fields::requireField);
        long verified = authorizedUntil(bearer, viewer);
        if (verified <= System.currentTimeMillis()) return finish(id, "REVOKED", null);

        synchronized (this) {
          if (windows.get(id) != window) return new Reply(id, "STOPPED", null);
          window.validUntil = Math.min(window.validUntil, verified);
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
