package io.gewu.platform.packages.preview;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.packages.preview.config.PreviewConfiguration;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import java.nio.file.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.*;

class PreviewConfigurationTest {
  @TempDir Path temp;
  StandardEnvironment environment(boolean admitted) throws Exception {
    var env = new StandardEnvironment();
    if (admitted) env.setActiveProfiles("t02-isolated-test");
    env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("gewu.t02.enabled", "true",
        "gewu.t05.enabled", "true", "gewu.t06.runtime-file", temp.resolve("preview.properties").toString())));
    return env;
  }
  void settings(String plugin) throws Exception {
    Files.write(temp.resolve("key.bin"), new byte[32]);
    Files.createDirectories(temp.resolve("resources"));
    Files.writeString(temp.resolve("preview.properties"), "resource.key-file=" + temp.resolve("key.bin").toString().replace('\\','/')
        + "\nresource.temp-directory=" + temp.resolve("resources").toString().replace('\\','/')
        + "\nmanagement.origin=http://manager.test:18080\nplugin.origin=" + plugin + "\n");
  }
  @Test void explicitPrivateSettingsAndCurrentProcessOwnTheResourceReader() throws Exception {
    settings("http://plugins.test:18081");
    var config = new PreviewConfiguration(environment(true));
    assertEquals("http://plugins.test:18081", config.previewOrigins().pluginOrigin());
    assertNotNull(config.previewCredentials());
    var host = new HostWorkspace(Files.createDirectory(temp.resolve("host")), "preview-host", "preview-workspace");
    var owner = config.previewReadOwner(host);
    assertEquals(ProcessHandle.current().pid(), owner.processId());
    assertEquals(host.fingerprint().value(), owner.hostFingerprint());
    assertEquals(ProcessHandle.current().info().startInstant().orElseThrow().toString(), owner.processStart());
  }
  @Test void noImplicitProductionAssemblyOrFallbackKey() throws Exception {
    assertThrows(IllegalStateException.class, () -> new PreviewConfiguration(environment(false)));
    settings("http://plugins.test:18081");
    Files.write(temp.resolve("key.bin"), new byte[31]);
    assertThrows(java.io.IOException.class, () -> new PreviewConfiguration(environment(true)));
  }
  @Test void sharedManagementOriginOrNonPrivateResourceDirectoryIsRejected() throws Exception {
    settings("http://manager.test:18080");
    assertThrows(IllegalArgumentException.class, () -> new PreviewConfiguration(environment(true)));
    settings("http://plugins.test:18081");
    Files.delete(temp.resolve("resources"));
    assertThrows(java.io.IOException.class, () -> new PreviewConfiguration(environment(true)));
  }
}
