package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.api.GraphWorkbenchController;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.node.ObjectNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.ACTOR;
import static org.junit.jupiter.api.Assertions.*;

/** 浏览器经工作台建图、纠错和保存，来源和积分包复用发布测试的发行件。目录与持久层使用隔离夹具。 */
class PowerCanvasIT {
  @TempDir Path root;

  @Test void minuteRevisionAndReceiptRecovery() throws Exception {
    try (var packages = new WindowTrialPackages(root, false, Path.of("../operator-examples/power-integral/target/packages"))) {
      var rows = new WindowTrialRows();
      var host = new PowerPublicationIT.Host();
      host.data = ScenarioPlanningTest.powerInput(packages.digests(), "0");
      var authority = new GraphSaveCoordinator(rows.saves, packages, Clock.systemUTC());
      var source = write(List.of(PowerPublicationIT.powerGrant(packages, host.data)));
      var directory = new WindowSourceDirectory(authority, () -> "[]", () -> "[]", () -> "[]", () -> source);
      var original = write(List.of(PowerPublicationIT.output()));
      var changed = write(List.of(((ObjectNode) PowerPublicationIT.output()).put("bindingRevision", "8")));
      var outputs = new AtomicReference<>(original);
      var service = new GraphWorkbenchService(rows.drafts, rows.saves, authority, packages.client,
          new GraphSemanticAnalyzer(), new StagePlanner(), null, Duration.ofSeconds(75),
          new GraphPointBindings(host, () -> "", outputs::get), null, host::grants, Optional.of(directory), null, null);
      var controller = new GraphWorkbenchController(service, null, null, Optional.empty());

      var graph = new AtomicReference<String>();
      var choices = new AtomicInteger();
      var saves = new AtomicInteger();
      WorkbenchBrowser.run(MockMvcBuilders.standaloneSetup(controller).build(), "plant", "power-canvas-local",
          write(packages.catalog()), call -> {
            var path = string(call, "path");
            // 先在选择后撤权、改版，再在已通过预检的第二次保存前改版。拒绝和回执均由控制器产生。
            if (path.endsWith("/output-targets") && saves.get() < 2) outputs.set(original);
            if (path.endsWith("/scenario-forms") && call.path("body").has("powerTarget")) {
              switch (choices.incrementAndGet()) {
                case 1 -> outputs.set("[]");
                case 2 -> outputs.set(changed);
              }
            }
            if (path.endsWith("/saves")) {
              graph.set(path.split("/")[6]);
              if (saves.incrementAndGet() == 2) outputs.set(changed);
            }
          });
      assertEquals(4, choices.get());
      assertEquals(3, saves.get());
      var audit = rows.drafts.snapshot(ACTOR, graph.get(), new Revision("1"));
      var http = rows.drafts.snapshot(ACTOR, graph.get(), new Revision("2"));
      assertEquals(http, rows.drafts.get(ACTOR, graph.get()).snapshot());
      assertEquals("DISCARD_AUDITED", read(audit.graphJson()).at("/terminals/0/mode").asString());
      assertEquals(0, read(audit.editorStateJson()).at("/scenarioPlan/targets").size());
      var terminal = read(http.graphJson()).at("/terminals/0");
      assertEquals("HTTP_RECEIPT", string(terminal, "mode"));
      assertEquals("energy", string(terminal, "targetId"));
      assertEquals("8", string(terminal, "bindingRevision"));
      assertEquals("8", read(http.editorStateJson()).at("/scenarioPlan/targets/0/bindingRevision").asString());
      assertEquals(read(audit.graphJson()).get("nodes"), read(http.graphJson()).get("nodes"));
    }
  }
}
