package io.gewu.platform.workbench;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.gewu.platform.workbench.admission.PackageServiceLocator;
import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;

class PackageServiceLocatorTest {
  @Test
  void discoveryIsExplicitAndResolvesCurrentInstancesWithoutFixedFallback() {
    var properties = new Properties();
    properties.setProperty("package-service-mode", "discovery");
    properties.setProperty("package-service-id", "gewu-package-test");
    var discovery = mock(DiscoveryClient.class);
    var locator = new PackageServiceLocator(properties, discovery);
    when(discovery.getInstances("gewu-package-test"))
        .thenReturn(
            List.of(
                new DefaultServiceInstance("a", "gewu-package-test", "127.0.0.1", 18001, false)))
        .thenReturn(
            List.of(
                new DefaultServiceInstance("b", "gewu-package-test", "127.0.0.1", 18002, false)))
        .thenReturn(List.of());
    assertEquals(URI.create("http://127.0.0.1:18001"), locator.origin());
    assertEquals(URI.create("http://127.0.0.1:18002"), locator.origin());
    assertThrows(IllegalStateException.class, locator::origin);
    verify(discovery, times(3)).getInstances("gewu-package-test");
  }

  @Test
  void fixedOriginDoesNotConsultRegistryAndMixedOrMissingModesFailClosed() {
    var properties = new Properties();
    properties.setProperty("package-service-url", "http://127.0.0.1:18003");
    var discovery = mock(DiscoveryClient.class);
    var locator = new PackageServiceLocator(properties, discovery);
    assertEquals(URI.create("http://127.0.0.1:18003"), locator.origin());
    verifyNoInteractions(discovery);
    properties.setProperty("package-service-mode", "discovery");
    properties.setProperty("package-service-id", "gewu-package-test");
    assertThrows(
        IllegalArgumentException.class, () -> new PackageServiceLocator(properties, discovery));
    properties.remove("package-service-url");
    assertThrows(IllegalArgumentException.class, () -> new PackageServiceLocator(properties, null));
  }

  @Test
  void malformedOrMismatchedRegistryOriginsCannotReceiveCredentials() {
    var properties = new Properties();
    properties.setProperty("package-service-mode", "discovery");
    properties.setProperty("package-service-id", "gewu-package-test");
    var discovery = mock(DiscoveryClient.class);
    var instance = mock(org.springframework.cloud.client.ServiceInstance.class);
    when(instance.getServiceId()).thenReturn("gewu-package-test");
    for (String uri :
        List.of(
            "http://user:secret@127.0.0.1:80",
            "file:///etc/passwd",
            "http://127.0.0.1:80/other",
            "http://127.0.0.1:80?token=x")) {
      when(instance.getUri()).thenReturn(URI.create(uri));
      when(discovery.getInstances("gewu-package-test")).thenReturn(List.of(instance));
      assertThrows(
          IllegalStateException.class,
          () -> new PackageServiceLocator(properties, discovery).origin());
    }
    when(instance.getUri()).thenReturn(URI.create("http://127.0.0.1:18004"));
    when(instance.getServiceId()).thenReturn("another-service");
    assertThrows(
        IllegalStateException.class,
        () -> new PackageServiceLocator(properties, discovery).origin());
  }
}
