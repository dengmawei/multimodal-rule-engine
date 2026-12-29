package io.gewu.platform.packages.planning;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.*;
import io.gewu.platform.packages.loading.PackageNodePlanner;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.checks.ManagedDeclarations;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.sdk.ResolveContext;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 委托规划在每次调用重新核验包和期限。跨节点不持久化请求配置或令牌。 */
public final class PackagePlanningService {
  private static final Set<String> PLANNING_CAPABILITIES = java.util.stream.Stream.concat(
      ManagedDeclarations.recognized().stream(), ManifestCapabilityRegistry.stages().entrySet().stream()
      .filter(entry -> entry.getValue() == Diagnostic.Phase.PLANNING || entry.getValue() == Diagnostic.Phase.DEPLOYMENT)
      .map(Map.Entry::getKey)).collect(java.util.stream.Collectors.toUnmodifiableSet());
  private final SamplingRecheck recheck = new SamplingRecheck(System::nanoTime);
  private final InstalledNodePlanner installed;
  private final Path workspace;
  private final Clock clock;
  private final long timeoutMillis;
  private final Semaphore capacity;
  private final Queue<InstalledNodePlanner.Session> closing = new ConcurrentLinkedQueue<>();
  private record Deadline(long authExpiry, long expiresAtNanos) {}

  public PackagePlanningService(InstalledNodePlanner installed, Path directory, Clock clock,
      long timeoutMillis, int capacity) throws IOException {
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
      throw new IOException("PLANNING_RPC_WORKSPACE_REQUIRED");
    if (timeoutMillis < 2_000 || timeoutMillis > 30_000 || capacity < 1 || capacity > 64)
      throw new IllegalArgumentException("PLANNING_RPC_BUDGET_INVALID");
    this.installed = Objects.requireNonNull(installed);
    this.workspace = directory.toRealPath();
    this.clock = Objects.requireNonNull(clock);
    this.timeoutMillis = timeoutMillis;
    this.capacity = new Semaphore(capacity);
  }

  public Scope authorize(TestIdentityRealm.Authentication actor, String space) {
    if (actor.service() == null) throw AdmissionException.forbidden();
    var now = clock.instant();
    actor.require(space, Permission.READ, now);
    return actor.require(space, Permission.GRAPH_WRITE, now);
  }

  public Response plan(TestIdentityRealm.Authentication actor, String space, Request request, PackageDigest requestDigest,
      long startedAtNanos)
      throws InterruptedException {
    return plan(actor, space, request, requestDigest, startedAtNanos, null);
  }

  public Response plan(TestIdentityRealm.Authentication actor, String space, Request request,
      PackageDigest requestDigest, long startedAtNanos, PackageDigest approval) throws InterruptedException {
    var scope = authorize(actor, space);
    var node = request.node();
    if (!node.spaceId().value().equals(space)) throw AdmissionException.forbidden();
    var deadline = new Deadline(Math.min(actor.user().expiresAt().toEpochMilli(), actor.service().expiresAt().toEpochMilli()),
        startedAtNanos + TimeUnit.MILLISECONDS.toNanos(timeoutMillis));
    ensureActive(deadline);
    if (!capacity.tryAcquire()) throw new AdmissionException("PLANNING_RPC_BUSY", 429);
    InstalledNodePlanner.Session session = null;
    try {
      var resources = node.context();
      // 设计期可解析这些声明。包注册、冻结计划和运行宿主仍分别校验实际能力。
      var context = new ResolveContext(node.nodeId(), resources.revision(), resources.resources(),
          PLANNING_CAPABILITIES);
      session = installed.prepare(scope, new AuditActor(actor.actorId(), actor.serviceActor()),
          new PlanningReadStore.Binding(node.operatorType(), node.packageDigest(), Long.parseLong(node.catalogGeneration().value())),
          deadline.authExpiry(), context, node.configJson(), Defaults.APPLY_DIRECT_LITERALS,
          new ValidationContext(request.requestId(), workspace, () -> remainingMillis(deadline) <= 0));

      var evidence = session.provenance();
      var basis = new Basis(new Identity(evidence.catalogOperationId()), new Identity(evidence.validationAttemptId()),
          new PackageDigest(evidence.inventoryDigest()));
      // 先依当次目录、信任、SDK 与原件准备完整私有会话。标识只隔离范围，不能授予任何权限。
      var key = SamplingRecheck.eligible(approval, node)
          ? SamplingRecheck.key(scope, actor.actorId(), actor.serviceActor(), approval, node, basis,
              evidence.source(), session.planner().verifiedMaterial()) : null;
      var prior = recheck.find(key, request);
      if (prior != null) {
        remaining(deadline);
        boolean discoveryOnly = request.phase() == PlanningWire.Phase.DISCOVER;
        var reply = new Response(requestDigest, request.phase(), "OK", basis, prior.discovery(),
            discoveryOnly ? prior.definition() : null, discoveryOnly ? null : prior.result(), List.of());
        complete(actor, space, request, deadline, session, key, reply, true);
        session = null;
        return reply;
      }

      var discovery = session.planner().discover(remaining(deadline));
      if (!discovery.code().equals("OK"))
        return reject(request, requestDigest, discovery.code(), discovery.diagnostics());
      var definition = new Definition(session.planner().canonicalConfigJson(), session.planner().configFingerprint(),
          discovery.ports());
      var frozen = PackagePlanningWire.discoveryDigest(node, basis, definition);
      ensureActive(deadline);
      if (request.phase() == PlanningWire.Phase.DISCOVER) {
        var reply = new Response(requestDigest, request.phase(), "OK", basis, frozen, definition, null, discovery.diagnostics());
        if (key != null) {
          complete(actor, space, request, deadline, session, key, reply, false);
          session = null;
        }
        return reply;
      }

      // 解析前重复发现并复核实际材料、配置、资源及端口，拒绝客户端伪造或失效的冻结证据。
      if (!frozen.equals(request.discoveryDigest()))
        return reject(request, requestDigest, "PLANNING_DISCOVERY_CHANGED", List.of(
            diagnostic("PLANNING_DISCOVERY_CHANGED", "/discoveryDigest", "原包、配置、端口或资源已变化，请重新预览")));
      var resolved = session.planner().resolve(request.inputs(), remaining(deadline));
      ensureActive(deadline);
      if (!resolved.code().equals("OK"))
        return reject(request, requestDigest, resolved.code(), resolved.diagnostics());
      var reply = new Response(requestDigest, request.phase(), "OK", basis, frozen, null, resolved.resolved(), resolved.diagnostics());
      if (key != null) {
        complete(actor, space, request, deadline, session, key, reply, false);
        session = null;
        if (discovery.diagnostics().isEmpty()) recheck.remember(key, request, definition, reply);
        ensureActive(deadline);
      }
      return reply;
    } catch (PackageNodePlanner.DefinitionRejected rejected) {
      return reject(request, requestDigest, rejected.diagnostic().code(), List.of(rejected.diagnostic()));
    } catch (PackageNodePlanner.ConfigurationRejected rejected) {
      var details = rejected.issues().stream().map(issue -> diagnostic("PLANNING_CONFIG_SCHEMA_REJECTED",
          issue.instancePointer(), "Configuration does not match its bundled schema")).toList();
      return reject(request, requestDigest, "PLANNING_CONFIG_SCHEMA_REJECTED", details);
    } catch (ValidationFailure failure) {
      ensureActive(deadline);
      if (failure.diagnostic().code().equals("DIGEST_MISMATCH"))
        return reject(request, requestDigest, "DIGEST_MISMATCH", List.of(
            diagnostic("DIGEST_MISMATCH", "/node/packageDigest", "读取的包内容与指定摘要不符")));
      return reject(request, requestDigest, failure.diagnostic().code(), List.of(failure.diagnostic()));
    } catch (IOException failure) {
      if ("PLUGIN_NOT_TRUSTED".equals(failure.getMessage()))
        throw new AdmissionException("PLUGIN_NOT_TRUSTED", 403);
      // 进程异常只保留受控故障码，避免把材料路径、配置或插件输出带到日志。
      String reason = failure.getMessage();
      System.getLogger(PackagePlanningService.class.getName()).log(System.Logger.Level.WARNING,
          "规划未完成 {0} / {1}", request.phase(),
          reason != null && reason.matches("PLANNING_[A-Z_]{1,64}") ? reason : "IO_FAILURE");
      throw new AdmissionException("PLANNING_RPC_UNAVAILABLE", 503);
    } finally {
      if (session == null) capacity.release();
      else closeOrRetain(session);
    }
  }

  /** 未证实关闭不得登记或返回复用内容。失败仍由 finally 的原回收路径持有会话和并发额度。 */
  private void complete(TestIdentityRealm.Authentication actor, String space, Request request, Deadline deadline,
                        InstalledNodePlanner.Session session, SamplingRecheck.Key key, Response reply, boolean reused)
      throws IOException {
    if (!session.planner().verifiedMaterial().equals(key.material())) throw new IOException("PLANNING_BINDING");
    session.close();
    authorize(actor, space);
    ensureActive(deadline);
    var content = reply.resolved() == null ? reply.definition() : reply.resolved();
    org.slf4j.LoggerFactory.getLogger(getClass()).info(
        "sampling-recheck approval={} node={} phase={} source={} discovery={} content={}"
            + " readUs={} validationUs={} unpackAndPlanUs={}",
        key.approval().value(), request.node().nodeId().value(), request.phase(), reused ? "REUSED" : "ISOLATED",
        reply.discoveryDigest().value(), PlanningFingerprint.of("planning-content-v1", content).value(),
        session.readUs(), session.validationUs(), session.unpackAndPlanUs());
    ensureActive(deadline);
  }

  private long remainingMillis(Deadline deadline) {
    return Math.min(deadline.authExpiry() - clock.millis(),
        TimeUnit.NANOSECONDS.toMillis(deadline.expiresAtNanos() - System.nanoTime()));
  }

  private void ensureActive(Deadline deadline) {
    if (remainingMillis(deadline) <= 0) throw timeout();
  }

  private Duration remaining(Deadline deadline) {
    long millis = remainingMillis(deadline);
    if (millis < 1000) throw timeout();
    return Duration.ofMillis(millis);
  }

  public void recoverSessions() {
    recheck.discardExpired();
    int count = closing.size();
    for (int i = 0; i < count; i++) {
      var session = closing.poll();
      if (session == null) break;
      closeOrRetain(session);
    }
  }

  private void closeOrRetain(InstalledNodePlanner.Session session) {
    try {
      session.close();
      capacity.release();
    } catch (IOException | RuntimeException notProven) {
      // 进程可能仍在使用隔离目录。保留会话和额度，由恢复扫描确认关闭完成。
      closing.add(session);
    }
  }

  private static Response reject(Request request, PackageDigest digest, String code, List<Diagnostic> details) {
    if (details.isEmpty() && code.startsWith("MANAGED_")) {
      String pointer = code.startsWith("MANAGED_STATE") ? "/stateDescriptors"
          : code.equals("MANAGED_CALLBACK_REQUIRED") ? "/backend/factoryClass"
          : code.equals("MANAGED_EVENT_TIME_REQUIRED") ? "/requirements/time/domain" : "/requiredCapabilities";
      details = List.of(diagnostic(code, pointer, "解析的入口、时间或状态与受管回调组合不符"));
    }
    return new Response(digest, request.phase(), code, null, null, null, null, details);
  }

  private static AdmissionException timeout() { return new AdmissionException("PLANNING_RPC_TIMEOUT", 503); }

  private static Diagnostic diagnostic(String code, String pointer, String message) {
    return new Diagnostic(code, Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(null, pointer, null), message, null, false, null);
  }
}
