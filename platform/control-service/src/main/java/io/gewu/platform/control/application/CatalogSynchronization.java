package io.gewu.platform.control.application;

import io.gewu.platform.asset.*;
import io.gewu.platform.asset.AssetCatalog.Grant;
import io.gewu.platform.asset.CatalogSync.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.*;
import java.io.*;
import java.util.*;
import java.util.function.Supplier;

/** 主题、物理实例、流和只读对端的对应关系由宿主管理。来源令牌与当前用户的采集权限分别核准。 */
public final class CatalogSynchronization {
  public record Route(String topic, DataStreamContract stream, ExternalCatalog peer, boolean scheduled) {
    public Source source() { return Source.of(stream.ref()); }
  }

  private final AcquisitionService acquisition;
  private final CatalogSync sync;
  private final Map<String, Route> routes;
  private final Supplier<Properties> credentials;

  public CatalogSynchronization(AcquisitionService acquisition, CatalogSync sync, Map<String, Route> routes,
                                Supplier<Properties> credentials) {
    this.acquisition = acquisition;
    this.sync = sync;
    this.routes = Map.copyOf(routes);
    this.credentials = credentials;
  }

  public Route route(String topic) {
    var route = routes.get(topic);
    if (route == null) throw new SecurityException();
    return route;
  }

  /** 每个请求只处理一个已登记来源。网络访问先于数据库锁，取完最后一页再次核对实例和委托。 */
  public final class Request {
    private final String bearer;
    private final String space;
    private final Route route;
    private final boolean write;

    public Request(String bearer, String space, String topic, boolean write) {
      this.bearer = bearer;
      this.space = space;
      this.write = write;
      var grant = authorize();
      route = route(topic);
      inspect(grant);
    }

    private Grant authorize() {
      return acquisition.access(bearer, space, write);
    }

    private Grant inspect(Grant grant) {
      grant.requireAccess(route.source().spaceId(), write);
      var origin = acquisition.inspect(grant, route.topic());
      if (!origin.sourceInstanceId().equals(route.source().sourceInstanceId().value()))
        throw new RunStartException("SOURCE_INSTANCE_CHANGED", 409);
      return grant;
    }

    private Optional<SourceBatch> external() {
      return Optional.ofNullable(route.peer()).map(peer -> peer.fetch(route.source(), () -> {
        authorize();
        return credentials.get().getProperty("peer." + route.source().sourceInstanceId().value());
      }));
    }

    private void localOnly() {
      if (!write || route.peer() != null) throw new SecurityException();
    }

    public Review file(Method format, InputStream input) throws IOException {
      localOnly();
      var batch = CatalogFile.read(route.source(), format, input);
      return sync.preview(inspect(authorize()), route.stream(), format, batch);
    }

    public Review discover(Revision version, int partition, long position, int limit) {
      localOnly();
      var samples = acquisition.preview(authorize(), route.topic(), route.stream(), partition, position, limit);
      var points = new LinkedHashMap<PointKey, Entry>();
      for (var sample : samples) {
        if (sample.pointer() != null) throw new RunStartException("INVALID_DISCOVERY_SAMPLE", 400);
        for (var reading : sample.readings()) {
          var entry = new Entry(reading.deviceId(), reading.deviceId().value(),
              reading.field().pointCode().value(), reading.field());
          points.putIfAbsent(entry.key(route.source()), entry);
        }
      }
      if (points.isEmpty()) throw new RunStartException("NO_DISCOVERY_SAMPLES", 400);
      var batch = SourceBatch.local(route.source(), version, List.copyOf(points.values()));
      return sync.preview(inspect(authorize()), route.stream(), Method.DISCOVERY, batch);
    }

    public Review pull() {
      if (!write || route.peer() == null) throw new SecurityException();
      var batch = external().orElseThrow();
      return sync.preview(inspect(authorize()), route.stream(), Method.HTTP, batch);
    }

    public Review current() {
      var latest = external();
      return sync.current(inspect(authorize()), route.stream(), latest);
    }

    public Review confirm(Revision version, Map<Identity, Map<String, Identity>> devices) {
      if (!write) throw new SecurityException();
      var latest = external();
      return sync.confirm(inspect(authorize()), route.stream(), version, latest, devices);
    }
  }

  /** 每轮独立取服务委托。单来源故障不阻塞其余来源，不记录凭据、原文或异常正文。 */
  public void poll() {
    for (var route : routes.values()) {
      if (!route.scheduled()) continue;
      try {
        var token = credentials.get().getProperty("preview." + route.source().sourceInstanceId().value());
        if (token == null || !token.matches("[A-Za-z0-9_-]{32,256}")) throw new SecurityException();
        new Request("Bearer " + token, route.source().spaceId().value(), route.topic(), true).pull();
      } catch (RuntimeException failure) {
        var reason = failure instanceof RunStartException known ? known.code()
            : failure instanceof SecurityException ? "FORBIDDEN" : "PREVIEW_FAILED";
        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
            "目录定时预览失败 {0} {1}", route.topic(), reason);
      }
    }
  }
}
