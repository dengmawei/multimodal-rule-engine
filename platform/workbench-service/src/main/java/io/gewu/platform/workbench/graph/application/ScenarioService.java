package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.workbench.graph.persistence.GraphScenarioMapper.*;
import java.time.Clock;
import java.util.*;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import static io.gewu.platform.workbench.graph.application.GraphDocuments.*;

/** 工作台拥有模板、整图试算依据和幂等回执。远程鉴权先于本地事务，锁内仅查本空间的权威记录。 */
public final class ScenarioService {
  private final GraphSaveCoordinator permissions;
  private final HttpPackageGraphClient packages;
  private final MyBatisGraphDraftStore drafts;
  private final GraphDraftMapper graphs;
  private final GraphScenarioMapper mapper;
  private final TransactionTemplate transaction;
  private final Clock clock;

  public ScenarioService(GraphSaveCoordinator permissions, HttpPackageGraphClient packages,
      MyBatisGraphDraftStore drafts, GraphDraftMapper graphs, GraphScenarioMapper mapper,
      TransactionTemplate transaction, Clock clock) {
    this.permissions = permissions;
    this.packages = packages;
    this.drafts = drafts;
    this.graphs = graphs;
    this.mapper = mapper;
    this.transaction = transaction;
    this.clock = clock;
  }

  public enum Action { APPLY, DISABLE, AUTHOR, PUBLISH, PRESSURE_DRAFT }

  private static String id(String value) { return new Identity(value).value(); }
  private static String uuid() { return UUID.randomUUID().toString(); }
  private static void one(int count) {
    if (count != 1) throw new IllegalStateException("SCENARIO_WRITE_NOT_COMMITTED");
  }
  private void live(GraphActor actor) {
    if (actor.validUntilMillis() <= clock.millis()) throw new GraphException("GRAPH_IDENTITY_EXPIRED",401);
  }
  private GraphActor author(String bearer, String space) {
    var actor = permissions.authorize(bearer,space,true);
    var debug = packages.authorizeDebug(bearer,space,true);
    if (!debug.actorId().equals(actor.actorId()) || !debug.tenantId().equals(actor.tenantId())
        || !debug.orgId().equals(actor.orgId())) throw new GraphException("FORBIDDEN",403);
    live(debug);
    return actor;
  }

  public JsonNode query(String bearer, String space, Action action, String request) {
    var actor = permissions.authorize(bearer,space,false);
    var row = mapper.find(actor,action.name(),id(request),false);
    if (row == null || row.receipt()==null) throw new GraphException("TEMPLATE_REQUEST_NOT_FOUND",404);
    return read(row.receipt());
  }

  // 空间、操作者、动作和请求 ID 共同确定一次命令。先查原回执，不能因后续停用或改版重裁旧请求。
  private JsonNode execute(GraphActor actor, Action action, String pathId, JsonNode body,
                           Function<String,Object> decide) {
    var request = id(string(body,"requestId"));
    var hash = PreparedGraphSnapshot.digest(List.of(pathId,write(body))).value();
    return transaction.execute(status -> {
      var operation = uuid();
      mapper.claim(actor,action.name(),request,operation,hash);
      var row = mapper.find(actor,action.name(),request,true);
      live(actor);
      if (row==null || !hash.equals(row.fingerprint())) throw new GraphException("TEMPLATE_REQUEST_CONFLICT",409);
      if (row.receipt()!=null) return read(row.receipt());
      if (!operation.equals(row.operationId())) throw new GraphException("TEMPLATE_RESULT_UNKNOWN",503);

      String receipt = write(decide.apply(request));
      live(actor);
      one(mapper.finish(operation,receipt));
      return read(receipt);
    });
  }

  private static List<TemperatureTemplate> versions(Template t) {
    return TemperatureTemplate.versions(t.versions());
  }

  private static TemperatureTemplate version(Template template, String revision) {
    new Revision(revision);
    var recipes = versions(template);
    if (revision.length()>3 || Integer.parseInt(revision)<1 || Integer.parseInt(revision)>recipes.size())
      throw new GraphException("TEMPLATE_REVISION_NOT_FOUND",404);
    return recipes.get(Integer.parseInt(revision)-1);
  }

  /** 停用后仍可核对历史图映射。读取只返回本空间已发布的公开定义，不返回作者或试算依据。 */
  public Object revision(String bearer, String space, String templateId, String revision) {
    var actor = permissions.authorize(bearer,space,false);
    var template = mapper.published(actor,id(templateId));
    if (template==null) throw new GraphException("TEMPLATE_REVISION_NOT_FOUND",404);

    var recipe = version(template,revision);
    live(actor);
    return Map.of("spaceId",space,"templateId",templateId,"templateRevision",revision,
        "nodes",recipe.nodes(),"definition",recipe.definition());
  }

  public Object directory(String bearer,String space) {
    var actor = permissions.authorize(bearer,space,false);
    var items = new ArrayList<Object>();
    for (var t : mapper.directory(actor)) {
      if (items.size()==200) throw new GraphException("TEMPLATE_DIRECTORY_LIMIT",413);
      var revisions = new ArrayList<Object>();
      var recipes = versions(t);
      int count = recipes.size();
      for (int i=count;i>0;i--) {
        var declaration = new HashMap<>(recipes.get(i-1).definition().declarations());
        declaration.put("revision",Integer.toString(i));
        revisions.add(declaration);
      }
      items.add(Map.of("templateId",t.templateId(),"name",t.title(),"state",t.state(),
          "canDisable",actor.writable() && actor.actorId().equals(t.ownerId()) && t.state().equals("ACTIVE"),
          "currentRevision",Integer.toString(count),"revisions",revisions));
    }
    live(actor);
    var result = Map.of("spaceId",space,"items",items);
    if (write(result).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES)
      throw new GraphException("TEMPLATE_DIRECTORY_LIMIT",413);
    return result;
  }

  private Template active(GraphActor actor,String templateId) {
    Template t = mapper.lock(actor,id(templateId));
    if (t==null || !Set.of("ACTIVE","DISABLED").contains(t.state()))
      throw new GraphException("TEMPLATE_REVISION_NOT_FOUND",404);
    if ("DISABLED".equals(t.state())) throw new GraphException("TEMPLATE_DISABLED",409);
    return t;
  }

  private static void owner(GraphActor actor, Template t, String current) {
    if (!actor.actorId().equals(t.ownerId())) throw new GraphException("FORBIDDEN",403);
    if (!Integer.toString(versions(t).size()).equals(current))
      throw new GraphException("TEMPLATE_REVISION_CONFLICT",409);
  }

  public JsonNode disable(String bearer,String space,String templateId,JsonNode body) {
    exact(body,"requestId","currentRevision");
    var actor = permissions.authorize(bearer,space,true);
    return execute(actor,Action.DISABLE,templateId,body,request -> {
      var t = active(actor,templateId);
      var current = string(body,"currentRevision");
      owner(actor,t,current);
      one(mapper.update(actor,new Template(templateId,t.ownerId(),t.title(),"DISABLED",t.versions())));
      return Map.of("spaceId",space,"requestId",request,"templateId",templateId,
          "currentRevision",current,"state","DISABLED");
    });
  }

  private GraphRows.Draft current(GraphActor actor,String graph,String revision) {
    var row = graphs.lock(actor,id(graph));
    if (row==null) throw new GraphException("GRAPH_NOT_FOUND",404);
    if (!row.revision().equals(revision)) throw new GraphException("GRAPH_REVISION_CONFLICT",409);
    return row;
  }

  // 复制仅重建本修订开放的参数。原规则身份和修订必须精确命中，布局、绑定、目标、凭据均不复制。
  private void verifyCopy(GraphActor actor, JsonNode copy, String templateId, String revision,
                          TemperatureTemplate recipe) {
    exact(copy,"graphId","revision");
    var graph = current(actor,string(copy,"graphId"),string(copy,"revision"));
    var source = read(graph.analysisJson()).path("templateSource");
    if (!templateId.equals(source.path("templateId").asString("")) ||
        !revision.equals(source.path("templateRevision").asString("")))
      throw new GraphException("TEMPLATE_REVISION_CONFLICT",409);

    recipe.verifyParameterSource(graph.graphJson());
  }

  public JsonNode apply(String bearer,String space,JsonNode body) {
    var fields = new ArrayList<>(List.of("requestId","title","templateId","templateRevision"));
    if (body.has("copyFrom")) fields.add("copyFrom");
    else if (body.has("overrides")) fields.add("overrides");
    exact(body,fields.toArray(String[]::new));
    var actor = permissions.authorize(bearer,space,true);
    var templateId = string(body,"templateId");
    var revision = string(body,"templateRevision");
    return execute(actor,Action.APPLY,templateId,body,request -> {
      // 与停用共用模板行锁，直至新图、图审计、场景回执同事务落库。
      var recipe = version(active(actor,templateId),revision);
      if (body.has("copyFrom")) verifyCopy(actor,body.get("copyFrom"),templateId,revision,recipe);

      var initial = recipe.initial(string(body,"title"),templateId,revision,body.get("overrides"));
      var created = drafts.createInitial(actor,uuid(),initial);

      var result = new HashMap<String,Object>();
      if (body.has("overrides")) result.put("overrides",body.get("overrides"));
      result.putAll(Map.of("spaceId",space,"requestId",request,"templateId",templateId,
          "templateRevision",revision,"graphId",created.graphId(),"resultRevision",created.resultRevision()));
      result.put("copyFrom",body.get("copyFrom"));
      return result;
    });
  }

  /** 每份方案单独提交。图修订和项号由服务生成命令身份，查证已成功项无需重新访问资产或锁定新修订。 */
  JsonNode pressureReceipt(GraphActor actor, String request) {
    var command = mapper.find(actor, Action.PRESSURE_DRAFT.name(), request, false);
    live(actor);
    return command == null || command.receipt() == null ? null : read(command.receipt());
  }

  JsonNode pressureDraft(GraphActor actor, String graph, String revision, String request,
                         int index, PreparedGraphSnapshot initial) {
    var command = read(write(Map.of("requestId", request, "revision", revision, "index", index)));
    return execute(actor, Action.PRESSURE_DRAFT, graph, command, ignored -> {
      current(actor, graph, revision);
      var created = drafts.createInitial(actor, uuid(), initial);
      return Map.of("requestId", request, "sourceGraphId", graph, "sourceRevision", revision,
          "index", index, "graphId", created.graphId(), "resultRevision", created.resultRevision());
    });
  }

  /** 只接受从真实来源向活动新版的显式选择。已保存的选择可原样延续，停用不追溯撤销既有草稿。 */
  void verifyUpgrade(GraphActor actor, PreparedGraphSnapshot base, DraftInput input) {
    var previous = read(base.editorStateJson()).get("parameterUpgrade");
    var choice = read(input.editorStateJson()).get("parameterUpgrade");
    if (Objects.equals(previous, choice)) return;
    var source = read(base.analysisJson()).get("templateSource");
    if (source == null || choice == null) throw new GraphException("TEMPLATE_REVISION_CONFLICT", 409);
    exact(choice, "templateId", "original", "revision", "choice");
    String templateId = string(source, "templateId");
    String original = string(source, "templateRevision");
    String target = string(choice, "revision");
    if (!templateId.equals(string(choice, "templateId")) || !original.equals(string(choice, "original"))
        || !Set.of("local", "latest").contains(string(choice, "choice")))
      throw new GraphException("TEMPLATE_REVISION_CONFLICT", 409);

    var template = mapper.published(actor, templateId);
    if (template == null) throw new GraphException("TEMPLATE_REVISION_NOT_FOUND", 404);
    if (!"ACTIVE".equals(template.state())) throw new GraphException("TEMPLATE_DISABLED", 409);
    String adopted = previous == null ? original : string(previous, "revision");
    var recipes = versions(template);
    if (!Integer.toString(recipes.size()).equals(target) || !adopted.matches("[1-9][0-9]{0,2}")
        || Integer.parseInt(adopted) >= recipes.size())
      throw new GraphException("TEMPLATE_REVISION_CONFLICT", 409);

    // 当前均温契约只开放有效期，默认和可保留范围均为 15000 ms。升级不换包、迁移绑定或转移写权。
    var from = recipes.get(Integer.parseInt(adopted) - 1);
    var to = recipes.get(recipes.size() - 1);
    if (!from.definition().equals(to.definition())) throw new GraphException("TEMPLATE_REBUILD_UNSUPPORTED", 422);
    version(template, original).verifyParameterSource(input.graphJson());
  }

  /** 按每次采样独立复算两泵等权均温，只有产生过完整拟输出的整图才具备另存依据。 */
  static boolean verified(PointTrials.Report report) {
    if (report.selectedNodeId()!=null) return false;
    boolean covered = false;
    for (var step : report.steps()) {
      if (!step.complete()) {
        if (step.output()!=null || step.meanC()!=null) return false;
        continue;
      }
      if (step.members().size()!=2 || step.members().get(0).assetId().equals(step.members().get(1).assetId())
          || step.members().stream().anyMatch(m -> !"VALID".equals(m.status()) || m.sample()==null
              || !m.assetId().equals(m.sample().assetId()))) return false;
      double expected = step.members().stream().mapToDouble(m -> m.sample().temperature()).average().orElseThrow();
      var output = step.output();
      if (!Double.isFinite(expected) || output==null || step.meanC()==null || step.meanC()!=expected
          || output.meanC()!=expected || !report.groupId().equals(output.groupId()) || output.targets().isEmpty())
        return false;
      covered = true;
    }
    return covered;
  }

  public void recordTrial(GraphActor actor,PointTrials.Report report) {
    var trial = new Trial(report.graphRevision(),report.planFingerprint(),uuid(),verified(report));
    // 与审阅、另存保持图在前、试算在后的锁序。迟到的旧修订不能覆盖新修订的依据。
    transaction.executeWithoutResult(status -> {
      current(actor,report.graphId(),report.graphRevision());
      live(actor);
      mapper.recordTrial(actor,report.graphId(),trial);
    });
  }

  private record Basis(TemperatureTemplate recipe, String reportId, String reviewId, String fingerprint) {}

  private Basis basis(GraphActor actor,String graph,String revision) {
    var row = current(actor,graph,revision);
    var trial = mapper.trial(actor,graph,true);
    if (trial==null || !trial.revision().equals(revision) || !trial.passed() || !"VALID".equals(row.analysisState()))
      throw new GraphException("TEMPLATE_TRIAL_REQUIRED",422);
    var snapshot = row.content();
    var recipe = TemperatureTemplate.extract(actor.spaceId(),revision,snapshot);
    if (!trial.fingerprint().equals(read(row.analysisJson()).path("plan").path("planFingerprint").asString("")))
      throw new GraphException("TEMPLATE_REVIEW_STALE",409);
    var review = PreparedGraphSnapshot.digest(List.of(snapshot.fingerprint().value(),trial.reportId())).value();
    return new Basis(recipe,trial.reportId(),review,trial.fingerprint());
  }

  public Object review(String bearer,String space,String graph,String revision) {
    var actor = author(bearer,space);
    var basis = transaction.execute(status -> basis(actor,graph,revision));
    live(actor);
    var source = Map.of("spaceId",space,"graphId",graph,"graphRevision",revision,"planFingerprint",basis.fingerprint());
    var trial = new HashMap<>(source);
    trial.putAll(Map.of("reportId",basis.reportId(),"scope","WHOLE_GRAPH","coverage","COMPLETE",
        "execution","SUCCEEDED","isolation","SIMULATED_ONLY","assertions","PASSED"));
    var review = new HashMap<>(basis.recipe().definition().declarations());
    review.putAll(source);
    review.putAll(Map.of("reviewId",basis.reviewId(),"trial",trial,"canCreate",true,
        "validation","VALID","sanitized",true,"rebuildable",true));
    return review;
  }

  public JsonNode create(String bearer,String space,JsonNode body) {
    exact(body,"requestId","name","graphId","graphRevision","planFingerprint","reportId","reviewId");
    var actor = author(bearer,space);
    var graph = string(body,"graphId");
    var revision = string(body,"graphRevision");
    return execute(actor,Action.AUTHOR,graph,body,request -> {
      var b = basis(actor,graph,revision);
      if (!b.fingerprint().equals(string(body,"planFingerprint")) || !b.reportId().equals(string(body,"reportId"))
          || !b.reviewId().equals(string(body,"reviewId"))) throw new GraphException("TEMPLATE_REVIEW_STALE",409);
      String name = string(body,"name").strip();
      if (name.isEmpty() || name.length()>256) throw new GraphException("INVALID_GRAPH_REQUEST",400);
      String template = uuid();
      one(mapper.insert(actor,new Template(template,actor.actorId(),name,"DRAFT",write(List.of(b.recipe())))));
      return Map.of("spaceId",space,"requestId",request,"graphId",graph,"graphRevision",revision,
          "planFingerprint",b.fingerprint(),"reviewId",b.reviewId(),"reportId",b.reportId(),
          "templateId",template,"revision","0","state","DRAFT");
    });
  }

  /** 发布与另存分开。创建者显式发布新目录项或向自己的活动模板追加修订，不覆盖历史。 */
  public JsonNode publish(String bearer,String space,String draft,JsonNode body) {
    exact(body,"requestId","templateId","currentRevision");
    var actor = author(bearer,space);
    return execute(actor,Action.PUBLISH,draft,body,request -> {
      var input = mapper.lock(actor,id(draft));
      if (input==null || !input.ownerId().equals(actor.actorId())) throw new GraphException("FORBIDDEN",403);
      if (!input.state().equals("DRAFT")) throw new GraphException("TEMPLATE_REVISION_CONFLICT",409);
      String templateId = string(body,"templateId");
      String current = string(body,"currentRevision");
      var releases = new ArrayList<TemperatureTemplate>();
      var target = input;
      if (draft.equals(templateId)) {
        if (!"0".equals(current)) throw new GraphException("TEMPLATE_REVISION_CONFLICT",409);
      } else {
        target = active(actor,templateId);
        owner(actor,target,current);
        releases.addAll(versions(target));
        if (releases.size()>=100) throw new GraphException("TEMPLATE_REVISION_LIMIT",422);
        one(mapper.update(actor,new Template(draft,input.ownerId(),input.title(),"PUBLISHED",input.versions())));
      }
      releases.addAll(versions(input));
      one(mapper.update(actor,new Template(templateId,target.ownerId(),target.title(),"ACTIVE",write(releases))));
      return Map.of("spaceId",space,"requestId",request,"templateId",templateId,
          "revision",Integer.toString(releases.size()),"state","ACTIVE");
    });
  }
}
