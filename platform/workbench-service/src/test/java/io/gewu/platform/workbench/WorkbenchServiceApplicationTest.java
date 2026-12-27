package io.gewu.platform.workbench;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.workbench.bootstrap.WorkbenchServiceApplication;
import io.gewu.platform.workbench.graph.application.GraphSaveCoordinator;
import io.gewu.platform.workbench.graph.application.PackageGraphClient;
import io.gewu.platform.workbench.graph.domain.GraphDraftStore;
import io.gewu.platform.workbench.preview.application.PreviewSessionService;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.*;

class WorkbenchServiceApplicationTest {
  @Test
  void startsIndependentAssemblyWithCloudVerifierAndNoPersistence() {
    SpringApplication app = new SpringApplication(WorkbenchServiceApplication.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    try (var context = app.run("--spring.main.banner-mode=off")) {
      assertTrue(context.containsBean("compositeCompatibilityVerifier"));
      assertFalse(context.containsBean("dataSource"));
      assertFalse(context.containsBean("graphSaveCoordinator"));
      assertEquals(
          "workbench-service", context.getEnvironment().getProperty("spring.application.name"));
    }
  }

  @Test
  void startsGraphAndPreviewTogetherThroughTheWorkbenchApplication(@TempDir Path directory) throws Exception {
    var db = Files.writeString(directory.resolve("connection.properties"),
        "jdbc.url=jdbc:mysql://127.0.0.1:1/test\njdbc.username=test\njdbc.password=unused\n");
    var proxy = Files.writeString(directory.resolve("proxy.properties"),
        "service-bearer=" + "T".repeat(40) + "\npackage-service-url=http://127.0.0.1:8102\n");
    var common = "connections.file=" + db.toString().replace('\\','/') + "\nservice.actor=test-workbench\n";
    var graph = Files.writeString(directory.resolve("graph.properties"),common);
    var preview = Files.writeString(directory.resolve("preview.properties"),common
        + "management.origin=http://127.0.0.1:8100\nplugin.origin=http://127.0.0.1:8101\nreconcile.delay-millis=60000\n");
    var app = new SpringApplication(WorkbenchServiceApplication.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    try (var context = app.run("--spring.main.banner-mode=off","--spring.profiles.active=t02-isolated-test",
        "--gewu.t02.proxy-file=" + proxy,
        "--gewu.graph-saves.enabled=true","--gewu.graph-saves.runtime-file=" + graph,
        "--gewu.isolated-trial.enabled=true","--gewu.isolated-trial.directory=" + directory,
        "--gewu.t06.workbench-enabled=true","--gewu.t06.workbench-file=" + preview)) {
      assertNotNull(context.getBean(GraphSaveCoordinator.class));
      assertNotNull(context.getBean(GraphDraftStore.class));
      assertNotNull(context.getBean(io.gewu.platform.workbench.preview.trial.IsolatedTrials.class));
      assertNotNull(context.getBean(PreviewSessionService.class));
      assertEquals("test-workbench",context.getBean(PackageGraphClient.class).serviceActor());
      assertNotSame(context.getBean("graphSaveDataSource"),context.getBean("previewSessionDataSource"));
    }
  }
}
