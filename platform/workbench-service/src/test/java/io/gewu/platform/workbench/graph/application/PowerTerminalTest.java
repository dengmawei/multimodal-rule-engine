package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;
import static org.junit.jupiter.api.Assertions.*;

class PowerTerminalTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final String HTTP = """
      {"nodeId":"integral","portId":"out","mode":"HTTP_RECEIPT","targetId":"energy",
       "bindingRevision":"7","resourceDigest":"%s"}
      """.formatted(DIGEST);
  private static final String EDITOR = """
      {"scenarioPlan":{"selection":{"kind":"POWER","groupId":"U01","roles":{"power":"power"}},
       "groupRevision":"1","bindingDigest":"%s","editSequence":1,"targets":[{"id":"energy","bindingRevision":"7"}]}}
      """.formatted(DIGEST);

  private DraftInput draft(String end, String editor) {
    return input("save", "1", "功率", "{\"nodes\":[],\"edges\":[],\"terminals\":[" + end + "]}", editor);
  }

  @Test void canonicalAndPairedOnlyInPower() {
    var saved = draft(HTTP, EDITOR);
    assertEquals(saved.graphJson(), input("read", "1", "功率", saved.graphJson(), saved.editorStateJson()).graphJson());
    var terminal = saved.terminals().get(0);
    assertEquals(new HttpReceipt(new Identity("energy"), new Revision("7"), new PackageDigest(DIGEST)),
        terminal.receipt());
    for (var editor : List.of("{}", EDITOR.replace("POWER", "WINDOW").replace("power", "temperature"),
        EDITOR.replace("energy", "wrong"), EDITOR.replace("\"7\"", "\"8\"")))
      assertThrows(IllegalArgumentException.class, () -> draft(HTTP, editor));
    for (var bad : List.of(HTTP + "," + HTTP, HTTP.replace("integral", "source"),
        HTTP.replace("HTTP_RECEIPT", "DISCARD_AUDITED"), HTTP.replace("\"resourceDigest\"", "\"url\""),
        HTTP.replace("\"out\"", "\"out\",\"credential\":\"forbidden\"")))
      assertThrows(IllegalArgumentException.class, () -> draft(bad, EDITOR));
    assertThrows(IllegalArgumentException.class, () -> new TerminalSpec(terminal.output(), TerminalMode.HTTP_RECEIPT));
    assertThrows(IllegalArgumentException.class, () -> new TerminalSpec(terminal.output(), TerminalMode.DISCARD_AUDITED,
        terminal.receipt()));
    var digest = new PackageDigest(DIGEST);
    var plan = new ExecutionPlan(new Identity("generic"), digest, digest, digest, List.of(), List.of(), List.of(),
        List.of(terminal));
    assertEquals("PLAN_TERMINAL_INVALID", assertThrows(IllegalArgumentException.class,
        () -> ExecutionPlanVerifier.verify(plan, List.of(), List.of(), plan.terminals(), Map.of(), Set.of())).getMessage());
  }

  @Test void auditedBytesRemainUnchanged() {
    var saved = draft("{\"nodeId\":\"integral\",\"portId\":\"out\",\"mode\":\"DISCARD_AUDITED\"}", "{}");
    assertEquals("{\"edges\":[],\"nodes\":[],\"terminals\":[{\"mode\":\"DISCARD_AUDITED\","
        + "\"nodeId\":\"integral\",\"portId\":\"out\"}]}", saved.graphJson());
    assertNull(saved.terminals().get(0).receipt());
    assertFalse(write(saved.terminals()).contains("receipt"));
  }
}
