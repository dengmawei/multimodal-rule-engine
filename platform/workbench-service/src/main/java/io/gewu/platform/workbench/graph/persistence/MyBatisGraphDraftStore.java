package io.gewu.platform.workbench.graph.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.domain.*;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工作台拥有的图事务：请求锁 → 图锁 → 不可变快照 → 当前修订 → 收据和审计。
 * 整个事务不调用远端；数据库异常向上传递为结果未知，调用方必须查原请求，不能擅自换 saveId。
 */
public final class MyBatisGraphDraftStore implements GraphDraftStore {
  private final GraphDraftMapper mapper;
  private final TransactionTemplate transaction;
  private final Clock clock;
  public MyBatisGraphDraftStore(GraphDraftMapper mapper, TransactionTemplate transaction, Clock clock) {
    this.mapper = Objects.requireNonNull(mapper);
    this.transaction = Objects.requireNonNull(transaction);
    this.clock = Objects.requireNonNull(clock);
  }
  private <T> T tx(Supplier<T> action) { return transaction.execute(status -> action.get()); }
  private void access(GraphActor who, boolean write) {
    Objects.requireNonNull(who);
    if (who.validUntilMillis() <= clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED", 401);
    if (write && !who.writable()) throw new GraphException("GRAPH_WRITE_FORBIDDEN", 403);
  }
  /** 先按组织空间分页，再用授权范围内的当前修订批量读标题。列表不加载规则正文和运行材料。 */
  @Override
  public Page directory(GraphActor who, String after) {
    if (after != null) new Identity(after);
    return tx(() -> {
      access(who, false);
      var rows = mapper.heads(who, after);
      if (rows.isEmpty()) return new Page(List.of(), null);

      var heads = rows.stream().limit(30).toList();
      var page = mapper.summaries(heads);
      if (page.size() != heads.size()) throw new GraphException("GRAPH_SNAPSHOT_MISSING", 503);
      access(who, false);
      return new Page(page, rows.size() > 30 ? heads.get(29).graphId() : null);
    });
  }

  private static void one(int changed) {
    if (changed != 1) throw new IllegalStateException("GRAPH_ATOMIC_WRITE_NOT_PERSISTED");
  }
  private static void owner(GraphRows.Write row, GraphActor who) {
    if (!row.tenantId().equals(who.tenantId()) || !row.orgId().equals(who.orgId())
        || !row.spaceId().equals(who.spaceId()) || !row.actorId().equals(who.actorId()))
      throw new GraphException("GRAPH_REQUEST_NOT_FOUND", 404);
    if (!row.serviceActor().equals(who.serviceActor())) throw new GraphException("GRAPH_HOLDER_MISMATCH", 403);
  }
  private static GraphRows.Draft found(GraphRows.Draft row) {
    if (row == null) throw new GraphException("GRAPH_NOT_FOUND", 404);
    new Revision(row.revision());
    return row;
  }
  private static GraphRows.Write proposal(GraphActor who, String action, String request, String graph,
                                         String expected, String fingerprint) {
    return new GraphRows.Write(UUID.randomUUID().toString(), who.tenantId(), who.orgId(), who.spaceId(),
        who.actorId(), who.serviceActor(), action, request, fingerprint, graph, expected, "PENDING", null, null);
  }
  /** 同一请求先锁定原责任。重试比较固定内容，绝不根据当前图修订重新执行已裁决请求。 */
  private GraphRows.Write claim(GraphActor who, GraphRows.Write proposed) {
    mapper.insertWrite(proposed);
    var row = mapper.lockWrite(who, proposed.action(), proposed.requestId());
    if (row == null) throw new IllegalStateException("GRAPH_REQUEST_NOT_PERSISTED");
    // 重试也可能等待请求锁；返回历史收据前仍须检查当前调用身份期限。
    access(who, true);
    owner(row, who);
    if (!row.requestFingerprint().equals(proposed.requestFingerprint()))
      throw new GraphException("GRAPH_REQUEST_CONFLICT", 409);
    // PENDING 只存在于本次未提交事务，不允许遗留/损坏记录被新调用冒领。
    if (row.outcome().equals("PENDING") && !row.operationId().equals(proposed.operationId()))
      throw new GraphException("GRAPH_WRITE_UNFINISHED", 503);
    return row;
  }
  private static GraphRows.Draft draft(GraphActor who, String graph, String revision, PreparedGraphSnapshot snapshot) {
    return new GraphRows.Draft(graph, who.tenantId(), who.orgId(), who.spaceId(), revision,
        snapshot.title(), snapshot.graphJson(), snapshot.editorStateJson(), snapshot.analysisJson(), snapshot.analysisState());
  }
  /** 收据及修改意图审计同事务；审计不可写时回滚快照/修订，不把日志当作持久证据。 */
  private GraphWriteReceipt finish(GraphActor who, GraphRows.Write decision) {
    access(who, true);
    one(mapper.decide(decision));
    one(mapper.audit(decision, UUID.randomUUID().toString()));
    return decision.receipt();
  }
  public GraphWriteReceipt create(GraphActor who, String request, String title) {
    return createInitial(who, request, PreparedGraphSnapshot.empty(title));
  }

  /** 仅接受服务端构造的未绑定初稿。没有可运行计划，首次正常保存仍须逐包发现和取得用途。 */
  public GraphWriteReceipt createInitial(GraphActor who, String request, PreparedGraphSnapshot empty) {
    access(who, true);
    new Identity(request);
    if (!empty.analysisState().equals("PARTIAL")) throw new IllegalArgumentException("expected partial draft");
    String fingerprint = PreparedGraphSnapshot.digest(List.of("CREATE", empty.fingerprint().value())).value();
    var proposed = proposal(who, "CREATE", request, UUID.randomUUID().toString(), null, fingerprint);
    return tx(() -> {
      var row = claim(who, proposed);
      if (!row.outcome().equals("PENDING")) return row.receipt();
      access(who, true);
      var initial = draft(who, row.graphId(), "0", empty);
      one(mapper.insertGraph(initial)); one(mapper.insertSnapshot(initial));
      return finish(who, row.decided("CREATED", null, "0"));
    });
  }
  public GraphWriteReceipt save(GraphActor who, String graph, String request, Revision expected, PreparedGraphSnapshot prepared) {
    access(who, true); new Identity(graph); new Identity(request);
    Objects.requireNonNull(expected); Objects.requireNonNull(prepared);
    String fingerprint = PreparedGraphSnapshot.digest(List.of("SAVE", graph, expected.value(), prepared.fingerprint().value())).value();
    var proposed = proposal(who, "SAVE", request, graph, expected.value(), fingerprint);
    return tx(() -> {
      var row = claim(who, proposed);
      if (!row.outcome().equals("PENDING")) return row.receipt();
      // 组织成员共享图，但每次查图仍限定 tenant/org/space；创建者不是唯一可编辑账户。
      var current = found(mapper.lock(who, graph));
      if (!current.revision().equals(expected.value()))
        return finish(who, row.decided("CONFLICT", current.revision(), null));
      var next = draft(who, graph, GraphRevisions.next(expected).value(), prepared);
      one(mapper.insertSnapshot(next)); one(mapper.advance(next, expected.value()));
      return finish(who, row.decided("SAVED", current.revision(), next.revision()));
    });
  }
  public GraphDraft get(GraphActor who, String graph) {
    access(who, false); new Identity(graph);
    return found(mapper.find(who, graph)).view();
  }
  public PreparedGraphSnapshot snapshot(GraphActor who, String graph, Revision revision) {
    access(who, false); new Identity(graph); Objects.requireNonNull(revision);
    // 已按组织和空间读取并校验图头，恰为目标修订时直接使用其不可变快照。
    var current = found(mapper.find(who, graph));
    if (revision.value().equals(current.revision())) return current.content();
    var row = mapper.snapshot(who, graph, revision.value());
    if (row == null) throw new GraphException("GRAPH_SNAPSHOT_NOT_FOUND", 404);
    return row.content();
  }
  public GraphWriteReceipt query(GraphActor who, String action, String request) {
    access(who, false); new Identity(request);
    if (!Set.of("CREATE", "SAVE").contains(action)) throw new IllegalArgumentException("unsupported graph action");
    var row = mapper.findWrite(who, action, request);
    if (row == null) return null;
    owner(row, who);
    if (row.outcome().equals("PENDING")) throw new GraphException("GRAPH_WRITE_UNFINISHED", 503);
    return row.receipt();
  }
}
