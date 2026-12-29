package io.gewu.platform.workbench.preview.trial;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.AUTH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 页面请求限定在测试空间，通过进程管道进入控制器。允许在请求前变更测试目录，不改请求正文。 */
final class WorkbenchBrowser {
  static void run(MockMvc mvc, String space, String script, String catalog, Consumer<JsonNode> before)
      throws Exception {
    var process = new ProcessBuilder("node", "tests/acceptance/" + script + ".mjs")
        .directory(Path.of("../workbench-ui").toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    try (var input = process.inputReader(UTF_8); var output = process.outputWriter(UTF_8)) {
      output.write(catalog + "\n");
      output.flush();
      for (String line; (line = input.readLine()) != null;) {
        var call = read(line);
        if (call.has("failure")) fail(string(call, "failure"));
        String path = string(call, "path");
        assertTrue(path.startsWith("/api/workbench/spaces/" + space + "/"));
        before.accept(call);
        var request = call.hasNonNull("body") ? post(path).contentType("application/json").content(write(call.get("body"))) : get(path);
        var result = mvc.perform(request.header("Authorization", AUTH)).andReturn().getResponse();
        output.write(write(Map.of("status", result.getStatus(), "json", read(result.getContentAsString(UTF_8)))) + "\n");
        output.flush();
      }
      assertEquals(0, process.waitFor());
    } finally {
      process.destroyForcibly();
    }
  }
}
