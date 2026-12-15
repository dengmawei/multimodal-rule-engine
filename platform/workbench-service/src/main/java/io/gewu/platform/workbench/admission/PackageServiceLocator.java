package io.gewu.platform.workbench.admission;

import java.net.URI;
import java.util.*;
import java.util.function.Supplier;
import io.gewu.platform.servicehttp.ServiceEndpoint;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.core.env.Environment;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.cloud.client.discovery.DiscoveryClient;

/** Transport selection only; registry membership does not confer identity or write authority. */
public final class PackageServiceLocator {
  private final URI fixed;
  private final String serviceId;
  private final DiscoveryClient discovery;
  private final Supplier<URI> loadBalanced;
  private final AtomicInteger selection = new AtomicInteger();

  public PackageServiceLocator(Properties properties, DiscoveryClient discovery) {
    this(properties, discovery, null);
  }

  public PackageServiceLocator(Properties properties, DiscoveryClient discovery, LoadBalancerClient loadBalancer) {
    String mode = properties.getProperty("package-service-mode", "fixed");
    this.discovery = discovery;
    if (mode.equals("fixed")) {
      if (properties.containsKey("package-service-id"))
        throw new IllegalArgumentException("AMBIGUOUS_SERVICE_LOCATION");
      fixed = checkedOrigin(URI.create(properties.getProperty("package-service-url", "")));
      serviceId = null;
      loadBalanced = null;
    } else if (mode.equals("discovery")) {
      if (discovery == null || properties.containsKey("package-service-url"))
        throw new IllegalArgumentException("DISCOVERY_CONFIGURATION_REQUIRED");
      serviceId = properties.getProperty("package-service-id", "");
      if (!serviceId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
        throw new IllegalArgumentException("EXPLICIT_SERVICE_ID_REQUIRED");
      fixed = null;
      loadBalanced = loadBalancer == null ? null : ServiceEndpoint.configured(null, serviceId, loadBalancer);
    } else throw new IllegalArgumentException("UNSUPPORTED_SERVICE_LOCATION_MODE");
  }

  /**
   * Exactly one target per request, without transport retries or a hidden fixed-origin fallback.
   */
  public URI origin() {
    if (fixed != null) return fixed;
    try {
      if (loadBalanced != null) return loadBalanced.get();
      var instances = discovery.getInstances(serviceId);
      if (instances == null || instances.isEmpty() || instances.size() > 256)
        throw new IllegalStateException("PACKAGE_SERVICE_UNAVAILABLE");
      var targets = new ArrayList<URI>();
      for (var instance : instances) {
        if (!serviceId.equals(instance.getServiceId()))
          throw new IllegalStateException("PACKAGE_SERVICE_UNAVAILABLE");
        targets.add(checkedOrigin(instance.getUri()));
      }
      return targets.get(Math.floorMod(selection.getAndIncrement(), targets.size()));
    } catch (RuntimeException failure) {
      // Registry exceptions may contain addresses or credentials; expose only this stable code.
      throw new IllegalStateException("PACKAGE_SERVICE_UNAVAILABLE");
    }
  }

  /** 外置 Spring 配置统一覆盖原本地代理文件中的寻址选项，凭据仍从私有文件读取。 */
  public static void applyOverrides(Properties settings, Environment environment) {
    String mode = environment.getProperty("gewu.t05.package-service-mode");
    if ("discovery".equals(mode)) settings.remove("package-service-url");
    if ("fixed".equals(mode)) settings.remove("package-service-id");
    for (String key : List.of("package-service-mode", "package-service-id", "package-service-url")) {
      String value = environment.getProperty("gewu.t05." + key);
      if (value != null) settings.setProperty(key, value);
    }
  }

  private static URI checkedOrigin(URI origin) {
    if (origin == null
        || !Set.of("http", "https").contains(origin.getScheme())
        || origin.getHost() == null
        || origin.getUserInfo() != null
        || origin.getRawQuery() != null
        || origin.getFragment() != null
        || !Set.of("", "/").contains(origin.getPath())
        || origin.getPort() == 0
        || origin.getPort() > 65535) throw new IllegalArgumentException("SERVICE_ORIGIN_REQUIRED");
    return origin;
  }
}
