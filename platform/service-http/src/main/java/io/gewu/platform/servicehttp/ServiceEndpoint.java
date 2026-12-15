package io.gewu.platform.servicehttp;

import java.net.URI;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;

/** 解析服务实例地址。寻址结果只用于传输，调用方仍需独立验证身份、授权和回执。 */
public final class ServiceEndpoint {
  private ServiceEndpoint() {}

  public static Supplier<URI> configured(String origin, String serviceId, LoadBalancerClient loadBalancer) {
    if (serviceId == null || serviceId.isBlank()) {
      URI fixed = checkedOrigin(URI.create(origin));
      return () -> fixed;
    }
    if (origin != null && !origin.isBlank()) throw new IllegalArgumentException("AMBIGUOUS_SERVICE_LOCATION");
    if (!serviceId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || loadBalancer == null) {
      throw new IllegalArgumentException("DISCOVERY_CONFIGURATION_REQUIRED");
    }

    return () -> {
      var instance = loadBalancer.choose(serviceId);
      if (instance == null || !serviceId.equals(instance.getServiceId())) {
        throw new IllegalStateException("UPSTREAM_SERVICE_UNAVAILABLE");
      }
      return checkedOrigin(instance.getUri());
    };
  }

  public static URI checkedOrigin(URI origin) {
    if (origin == null || !Set.of("http", "https").contains(origin.getScheme())
        || origin.getHost() == null || origin.getUserInfo() != null || origin.getRawQuery() != null
        || origin.getFragment() != null || !Set.of("", "/").contains(origin.getRawPath())
        || origin.getPort() == 0 || origin.getPort() > 65535) {
      throw new IllegalArgumentException("SERVICE_ORIGIN_REQUIRED");
    }
    return origin;
  }
}
