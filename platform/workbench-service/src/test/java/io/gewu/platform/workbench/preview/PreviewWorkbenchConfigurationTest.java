package io.gewu.platform.workbench.preview;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.workbench.preview.config.PreviewWorkbenchConfiguration;
import java.nio.file.*;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class PreviewWorkbenchConfigurationTest {
  @TempDir Path directory;
  Path save(String name,Properties p) throws Exception {
    Path file=directory.resolve(name); try(var out=Files.newBufferedWriter(file)) { p.store(out,"test only"); } return file;
  }
  MockEnvironment environment(boolean isolated) throws Exception {
    var db=new Properties(); db.setProperty("jdbc.url","jdbc:mysql://127.0.0.1:1/test"); db.setProperty("jdbc.username","test"); db.setProperty("jdbc.password","unused");
    var proxy=new Properties(); proxy.setProperty("service-bearer","T".repeat(40)); proxy.setProperty("package-service-url","http://localhost:8102");
    var runtime=new Properties(); runtime.setProperty("connections.file",save("connections.properties",db).toString());
    runtime.setProperty("service.actor","test-workbench"); runtime.setProperty("management.origin","http://localhost:8100"); runtime.setProperty("plugin.origin","http://localhost:8101");
    var env=new MockEnvironment().withProperty("gewu.t06.workbench-file",save("preview.properties",runtime).toString())
        .withProperty("gewu.t02.proxy-file",save("proxy.properties",proxy).toString());
    if(isolated) env.setActiveProfiles("t02-isolated-test"); return env;
  }
  @Test void explicitlyRequiresIsolatedProfile() throws Exception {
    var env=environment(false); assertThrows(IllegalStateException.class,()->new PreviewWorkbenchConfiguration(env));
  }
  @Test void loadsPrivateSettingsAndConstructsAdapterWithoutOpeningDatabase() throws Exception {
    var configuration=new PreviewWorkbenchConfiguration(environment(true));
    assertEquals("http://localhost:8101",configuration.workbenchPreviewOrigins().pluginOrigin());
    assertEquals("test-workbench",configuration.packagePreviewClient(null, null).serviceActor());
    try(var source=configuration.previewSessionDataSource()) { assertEquals(0,source.getHikariPoolMXBean().getTotalConnections()); }
  }
  @Test void rejectsUnboundedSettingsAndMissingConfiguration() throws Exception {
    var env=environment(true); Path file=Path.of(env.getRequiredProperty("gewu.t06.workbench-file"));
    Files.writeString(file,"\nreconcile.batch=1000000\n",StandardOpenOption.APPEND);
    assertThrows(IllegalArgumentException.class,()->new PreviewWorkbenchConfiguration(env));
  }
}
