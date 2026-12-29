package io.gewu.platform.workbench.graph.client;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.sdk.InputContracts;
import io.gewu.platform.plan.OperatorPlanAdmission;
import io.gewu.platform.workbench.admission.*;
import io.gewu.platform.workbench.graph.application.GraphSemanticAnalyzer.*;
import io.gewu.platform.workbench.graph.domain.LogicalGraph;
import java.io.IOException;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Duration;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 一次图分析绑定自己的请求身份、输入及冻结资源。各阶段可到不同包服务实例。 */
public final class HttpPackagePlanningClient {
  private static final Logger LOG = LoggerFactory.getLogger(HttpPackagePlanningClient.class);
  private static final Duration MAX_GRAPH_BUDGET = Duration.ofSeconds(75);
  private final PackageServiceLocator locator;
  private final String serviceBearer;
  private final Duration timeout;
  private final FeignJsonTransport http;
  private final TransportJsonCodec diagnostics = new TransportJsonCodec();

  public HttpPackagePlanningClient(PackageServiceLocator locator, String serviceBearer, Duration timeout) {
    this.locator = Objects.requireNonNull(locator);
    if (serviceBearer == null || !serviceBearer.matches("[A-Za-z0-9_-]{32,256}"))
      throw new IllegalArgumentException("explicit planning service credential required");
    if (timeout.toMillis() < 500 || timeout.compareTo(Duration.ofSeconds(35)) > 0)
      throw new IllegalArgumentException("bounded planning timeout required");
    this.serviceBearer = serviceBearer;
    this.timeout = timeout;
    http = new FeignJsonTransport(timeout);
  }

  public NodePlanner bind(String userBearer, Identity spaceId, Map<Identity, Context> frozenContexts) {
    return bound(userBearer,spaceId,frozenContexts,null);
  }

  public NodePlanner bind(String userBearer, Identity spaceId, Map<Identity, Context> frozenContexts, Duration graphBudget) {
    requireGraphBudget(graphBudget);
    return bound(userBearer,spaceId,frozenContexts,System.nanoTime() + graphBudget.toNanos());
  }

  public static void requireGraphBudget(Duration budget) {
    if (budget.toMillis() < 500 || budget.compareTo(MAX_GRAPH_BUDGET) > 0) {
      throw new IllegalArgumentException("bounded graph planning deadline required");
    }
  }

  private Bound bound(String userBearer, Identity spaceId, Map<Identity, Context> frozenContexts, Long deadline) {
    if (userBearer == null || !userBearer.matches("Bearer [A-Za-z0-9_-]{32,256}"))
      throw new IllegalArgumentException("explicit planning user credential required");
    return new Bound(userBearer, Objects.requireNonNull(spaceId), Map.copyOf(frozenContexts),deadline);
  }

  private record Exchange(String request, String reply, Response response) {}
  public record Receipt(String discovery, String discovered, String resolution, String resolved) {}

  /** 试算仅接收本轮已通过出处、请求和内容核对的两阶段原文。普通预览不保留原文。 */
  public NodePlanner capture(String bearer, Identity space, Map<Identity, Context> contexts,
                             Duration budget, Map<String, Receipt> receipts) {
    requireGraphBudget(budget);
    var planner = bound(bearer, space, contexts, System.nanoTime() + budget.toNanos());
    planner.receipts = Objects.requireNonNull(receipts);
    return planner;
  }
  /** 只有工作台已核准的冻结采样修订走此通道。编辑预览和试算不会携带重验标识。 */
  public NodePlanner sampling(String bearer, Identity space, Map<Identity, Context> contexts,
      Duration budget, PackageDigest revision, Map<String, Receipt> receipts) {
    requireGraphBudget(budget);
    var planner = bound(bearer, space, contexts, System.nanoTime() + budget.toNanos());
    planner.revision = PlanningFingerprint.of("sampling-recheck-v1",
        List.of(Objects.requireNonNull(revision), receipts == null ? "draft" : "expanded"));
    planner.receipts = receipts;
    return planner;
  }

  private record Accepted(Node request, Basis basis, PackageDigest digest, Discovery proof, Exchange exchange) {}

  private final class Bound implements NodePlanner {
    private final String bearer;
    private final Identity space;
    private final Map<Identity, Context> contexts;
    private final Long deadline;
    private final Map<String, Accepted> discoveries = new HashMap<>();
    private PackageDigest revision;
    private Map<String, Receipt> receipts;

    private Bound(String bearer, Identity space, Map<Identity, Context> contexts,Long deadline) {
      this.bearer = bearer;
      this.space = space;
      this.contexts = contexts;
      this.deadline = deadline;
    }

    private Duration remaining(Request request) throws IOException {
      if (deadline == null) return timeout;
      long remainder = deadline - System.nanoTime();
      if (remainder <= 0) {
        LOG.warn("GRAPH_PLANNING_BUDGET_EXPIRED requestId={} phase={} node={}",
            request.requestId().value(), request.phase(), request.node().nodeId().value());
        throw new IOException("GRAPH_PLANNING_TIMEOUT");
      }
      return Duration.ofNanos(Math.min(timeout.toNanos(),remainder));
    }

    @Override
    public Reply<Discovery> discover(LogicalGraph.Node node) throws IOException, InterruptedException {
      var id = new Identity(node.nodeId());
      var context = contexts.get(id);
      discoveries.remove(node.nodeId());
      if (context == null) return new Reply<>("PLANNING_CONTEXT_REQUIRED", null, List.of());
      var binding = node.packageBinding();
      var command = new Node(space, id, new PackageDigest(binding.digest()), binding.operatorType(),
          new Revision(Long.toString(binding.generation())), node.configJson(), context);
      var request = new Request(requestId(), PlanningWire.Phase.DISCOVER, command, null, null);
      var exchange = send(bearer, request, remaining(request), revision);
      var result = exchange.response();
      if (!result.code().equals("OK")) return new Reply<>(result.code(), null, result.diagnostics());
      var definition = result.definition();
      if (!result.discoveryDigest().equals(PackagePlanningWire.discoveryDigest(command, result.basis(), definition)))
        throw invalid();
      var proof = new Discovery(id.value(), binding, result.basis().validationAttempt(), definition.canonicalConfigJson(),
          definition.configFingerprint(), definition.ports(), PlanningFingerprint.of("node-resource-context-v1", command.context()));
      discoveries.put(proof.nodeId(), new Accepted(command, result.basis(), result.discoveryDigest(), proof, exchange));
      return new Reply<>("OK", proof, result.diagnostics());
    }

    @Override
    public Reply<Resolution> resolve(Discovery discovery, InputContracts inputs) throws IOException, InterruptedException {
      var accepted = discoveries.get(discovery.nodeId());
      if (accepted == null || !accepted.proof().equals(discovery)) throw invalid();
      var request = new Request(requestId(), PlanningWire.Phase.RESOLVE, accepted.request(), accepted.digest(), inputs);
      var exchange = send(bearer, request, remaining(request), revision);
      var result = exchange.response();
      if (!result.code().equals("OK")) return new Reply<>(result.code(), null, result.diagnostics());
      if (!result.basis().equals(accepted.basis()) || !result.discoveryDigest().equals(accepted.digest())) throw invalid();
      // 按两次实际发送的字节核对发现、输入和精确安装依据。原文仅在本次分析中保留。
      try {
        OperatorPlanAdmission.Proof.capture(accepted.exchange().request(), accepted.exchange().reply(),
            exchange.request(), exchange.reply());
      } catch (IllegalArgumentException mismatch) {
        throw invalid();
      }
      if (receipts != null) receipts.put(discovery.nodeId(), new Receipt(accepted.exchange().request(),
          accepted.exchange().reply(), exchange.request(), exchange.reply()));
      return new Reply<>("OK", new Resolution(discovery.binding(), result.basis().validationAttempt(), result.resolved()),
          result.diagnostics());
    }
  }

  private Exchange send(String bearer, Request value, Duration budget, PackageDigest revision)
      throws IOException, InterruptedException {
    String body = PackagePlanningWire.write(value);
    PackageDigest digest = PlanningWire.digest(body);
    FeignJsonTransport.Reply response;
    long started = System.nanoTime();
    try {
      String path = "/internal/package-planning/spaces/" + value.node().spaceId().value() + "/nodes";
      var headers = new HashMap<>(Map.of("Content-Type", "application/json", "Accept", "application/json",
          "Authorization", bearer, "X-Gewu-Service-Authorization", "Bearer " + serviceBearer));
      if (revision != null) headers.put("X-Gewu-Sampling-Recheck", revision.value());
      // 两阶段解析共用分析预算，这里按剩余时间发起一次调用。
      response = http.send("POST", locator.origin().resolve(path), headers, body, budget, PackagePlanningWire.MAX_BYTES);
    } catch (IOException | RuntimeException failure) {
      LOG.warn("PACKAGE_PLANNING_TRANSPORT_UNKNOWN requestId={} phase={} node={} budgetMs={} elapsedMs={} graphLimited={}",
          value.requestId().value(), value.phase(), value.node().nodeId().value(), budget.toMillis(), elapsedMillis(started),
          budget.compareTo(timeout) < 0);
      throw new IOException("PACKAGE_PLANNING_UNAVAILABLE");
    }
    // 只记录受限身份及调用口径，配置、资源内容、身份头和远端响应均不进入日志。
    if (response.statusCode() >= 500) {
      LOG.warn("PACKAGE_PLANNING_REMOTE_FAILURE requestId={} phase={} node={} status={} budgetMs={} elapsedMs={}",
          value.requestId().value(), value.phase(), value.node().nodeId().value(), response.statusCode(),
          budget.toMillis(), elapsedMillis(started));
    } else {
      LOG.debug("PACKAGE_PLANNING_REPLY requestId={} phase={} node={} status={} budgetMs={} elapsedMs={}",
          value.requestId().value(), value.phase(), value.node().nodeId().value(), response.statusCode(),
          budget.toMillis(), elapsedMillis(started));
    }
    boolean json = response.headers().firstValue("Content-Type")
        .map(type -> type.split(";", 2)[0].strip().equalsIgnoreCase("application/json")).orElse(false);
    if (!json) throw invalid();
    String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body())).toString();
    try {
      if (response.statusCode() == 200) {
        var reply = PackagePlanningWire.response(raw);
        // 解析必须是此次逐边输入产生的回执。仅匹配节点、包或验证尝试无法证明没有重放。
        if (reply.phase() != value.phase() || !reply.requestDigest().equals(digest)) throw invalid();
        return new Exchange(body, raw, reply);
      }
      if (response.statusCode() >= 400 && response.statusCode() < 500) {
        var error = diagnostics.read(raw, Diagnostic.class);
        if (error.phase() == Diagnostic.Phase.PLANNING && error.severity() == Diagnostic.Severity.ERROR
            && !error.code().equals("OK") && !error.retryable())
          return new Exchange(body, raw, new Response(digest, value.phase(), error.code(),
              null, null, null, null, List.of(error)));
      }
    } catch (WireException malformed) {
      throw invalid();
    }
    throw new IOException("PACKAGE_PLANNING_UNAVAILABLE");
  }

  private static long elapsedMillis(long started) {
    return Duration.ofNanos(System.nanoTime() - started).toMillis();
  }

  private static Identity requestId() { return new Identity(UUID.randomUUID().toString()); }

  private static IOException invalid() { return new IOException("PACKAGE_PLANNING_PROOF_INVALID"); }
}
