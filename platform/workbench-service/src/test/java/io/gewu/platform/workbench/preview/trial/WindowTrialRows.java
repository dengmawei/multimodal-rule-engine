package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
import java.time.Clock;
import java.util.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import static io.gewu.platform.workbench.preview.trial.TrialReplayIT.ACTOR;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 单主体、按图与修订区分、串行的内存行。创建、修订 CAS、意图状态机和用途校验仍由原工作台存储适配器执行。 */
final class WindowTrialRows {
  private final Map<String, GraphRows.Write> writes = new HashMap<>();
  private final Map<List<String>, PreparedGraphSnapshot> versions = new HashMap<>();
  private final Map<String, GraphSaveReference> refs = new HashMap<>();
  final GraphDraftMapper graph = mock(GraphDraftMapper.class, CALLS_REAL_METHODS);
  final TransactionTemplate tx;
  final MyBatisGraphDraftStore drafts;
  private final Map<String, String> heads = new HashMap<>();
  private final Map<String, GraphSaveIntent> intents = new HashMap<>();
  final GraphSaveStore saves;

  WindowTrialRows() { this(ACTOR); }

  WindowTrialRows(GraphActor actor) {
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    tx = new TransactionTemplate(manager);
    var save = mock(GraphSaveMapper.class, CALLS_REAL_METHODS);
    drafts = new MyBatisGraphDraftStore(graph, tx, Clock.systemUTC());
    saves = new MyBatisGraphSaveStore(save, graph, tx, Clock.systemUTC());

    when(graph.insertWrite(any())).thenAnswer(call -> {
      GraphRows.Write row = call.getArgument(0);
      assertNull(writes.putIfAbsent(row.requestId(), row));
      return 1;
    });
    when(graph.lockWrite(eq(actor), anyString(), anyString())).thenAnswer(call -> writes.get(call.getArgument(2)));
    when(graph.decide(any())).thenAnswer(call -> {
      GraphRows.Write row = call.getArgument(0);
      return writes.replace(row.requestId(), row) != null ? 1 : 0;
    });
    when(graph.audit(any(), anyString())).thenReturn(1);
    when(graph.insertGraph(any())).thenAnswer(call -> {
      GraphRows.Draft row = call.getArgument(0);
      return heads.putIfAbsent(row.graphId(), row.revision()) == null ? 1 : 0;
    });
    when(graph.insertSnapshot(any())).thenAnswer(call -> {
      GraphRows.Draft row = call.getArgument(0);
      return versions.putIfAbsent(List.of(row.graphId(), row.revision()), row.content()) == null ? 1 : 0;
    });
    when(graph.advance(any(), anyString())).thenAnswer(call -> {
      GraphRows.Draft row = call.getArgument(0);
      return heads.replace(row.graphId(), call.getArgument(1), row.revision()) ? 1 : 0;
    });
    when(graph.graphRevision(eq(actor), anyString(), anyBoolean())).thenAnswer(call -> heads.get(call.getArgument(1)));
    when(graph.snapshotContent(anyString(), anyString())).thenAnswer(call ->
        versions.get(List.of(call.<String>getArgument(0), call.<String>getArgument(1))));

    when(save.insert(any())).thenAnswer(call -> {
      GraphSaveIntent row = call.getArgument(0);
      return intents.putIfAbsent(row.saveId(), row) == null ? 1 : 0;
    });
    when(save.lockRequest(eq(actor), anyString())).thenAnswer(call -> intents.get(call.getArgument(1)));
    when(save.findRequest(eq(actor), anyString())).thenAnswer(call -> intents.get(call.getArgument(1)));
    when(save.lock(anyString())).thenAnswer(call -> find(call.getArgument(0)));
    when(save.find(anyString())).thenAnswer(call -> find(call.getArgument(0)));
    when(save.insertReference(any())).thenAnswer(call -> {
      GraphSaveReference ref = call.getArgument(0);
      assertNotNull(find(ref.operationId()));
      return refs.putIfAbsent(ref.referenceId(), ref) == null ? 1 : 0;
    });
    when(save.references(anyString())).thenAnswer(call ->
        refs.values().stream().filter(r -> r.operationId().equals(call.getArgument(0))).toList());
    when(save.acquire(anyString(), any())).thenAnswer(call -> {
      GraphReferenceProof proof = call.getArgument(1);
      var ref = refs.get(proof.referenceId());
      assertEquals("PLANNED", ref.state());
      proof.matches(find(call.getArgument(0)), ref);
      refs.put(ref.referenceId(), new GraphSaveReference(ref.operationId(), ref.bindingKey(), ref.referenceId(),
          ref.requestId(), ref.digest(), ref.operatorType(), ref.generation(), ref.ownership(), "ACQUIRED",
          proof.catalogOperationId(), proof.sourceOperationId(), proof.validationAttemptId()));
      return 1;
    });
    when(save.phase(anyString(), anyString(), anyString(), nullable(String.class))).thenAnswer(call -> {
      var row = find(call.getArgument(0));
      if (!row.phase().equals(call.getArgument(1))) return 0;
      intents.put(row.saveId(), new GraphSaveIntent(row.operationId(), row.tenantId(), row.orgId(), row.spaceId(), row.actorId(),
          row.serviceActor(), row.saveId(), row.graphId(), row.expectedRevision(), row.fingerprint(),
          call.getArgument(2), call.getArgument(3), row.title(), row.graphJson(), row.editorStateJson(),
          row.analysisJson(), row.analysisState(), row.deadlineMillis()));
      return 1;
    });
    when(save.audit(any(), anyString(), nullable(String.class), anyString())).thenReturn(1);
    when(save.savedRequestIds(eq(actor), anyString(), anyString())).thenAnswer(call -> writes.values().stream()
        .filter(row -> row.graphId().equals(call.getArgument(1)) && "SAVED".equals(row.outcome())
            && row.resultRevision().equals(call.getArgument(2))).map(GraphRows.Write::requestId).toList());
    when(save.committedMatching(eq(actor), anyString(), anyList())).thenAnswer(call ->
        intents.values().stream().filter(intent -> intent.graphId().equals(call.getArgument(1)) && "COMMITTED".equals(intent.phase())
            && call.<List<String>>getArgument(2).contains(intent.operationId())).findFirst().orElse(null));
  }

  private GraphSaveIntent find(String id) {
    return intents.values().stream().filter(row -> row.operationId().equals(id)).findFirst().orElse(null);
  }
}
