package io.gewu.platform.workbench.graph.application;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 仅代理测试用。模拟管理员在读目录后更换一项目标修订，目标范围判断由实际工作台执行。 */
class ScenarioTargetsBrowserFixture {
  @Test void targets(@TempDir Path root) throws Exception {
    assertTrue(Boolean.getBoolean("scenario.archives"), "需要实际算子包");
    var fixture = new ScenarioPlanningTest();
    fixture.root = root;
    fixture.outputDirectory = () -> GraphDocuments.write(List.of("each", "change", "period", "point", "outside")
        .stream().map(id -> target(id, Files.exists(root.resolve("rotate")))).toList());
    try {
      fixture.start();
      fixture.targetsBrowser();
    } finally {
      fixture.stop();
    }
  }

  private Map<String, Object> target(String id, boolean rotated) {
    var row = new HashMap<String, Object>();
    row.put("id", id);
    row.put("spaceId", "plant");
    row.put("objectId", id.equals("outside") ? "U02" : "U01");
    row.put("bindingRevision", id.equals("each") && rotated ? "4" : "3");
    row.put("kind", id.equals("point") ? "POINT" : "HTTP");
    row.put("fields", Map.of("dp", Map.of("type", "FLOAT64", "unit", "MPa")));
    var members = List.of("P101", "P102");
    if (!id.equals("outside")) row.put("memberIds", members);
    if (id.equals("point")) {
      row.put("pointScope", Map.of("pointCode", "dp", "members", members.stream().map(asset ->
          Map.of("assetId", asset, "businessPointId", asset + ".dp",
              "inputs", List.of("inlet", "outlet").stream().map(role -> Map.of(
                  "role", role, "kind", "VALUE",
                  "point", Map.of("assetId", asset, "businessPointId", asset + "." + role))).toList())).toList()));
    }
    return row;
  }
}
