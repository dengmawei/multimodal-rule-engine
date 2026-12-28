package io.gewu.platform.control.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.PointRule.Action;
import io.gewu.platform.control.domain.RunTransfer.Scope;
import io.gewu.platform.control.domain.RunTransfer.State;
import io.gewu.platform.control.domain.SampleObservation.Viewer;
import io.gewu.platform.control.persistence.RunTransferMapper;
import java.util.*;
import static io.gewu.platform.control.client.ControlJson.read;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 只读关联受管计算和采样父运行。中断事实来自控制库，在运行审计定位另须核实本机原会话。 */
public final class ManagedSamplingObservations {
  private final ManagedRunHost host;
  private final RunTransferMapper mapper;
  private final java.util.function.Supplier<SamplingRuntimeSessions> sessions;

  public ManagedSamplingObservations(ManagedRunHost host, RunTransferMapper mapper) {
    this(host, mapper, () -> null);
  }

  public ManagedSamplingObservations(ManagedRunHost host, RunTransferMapper mapper,
      java.util.function.Supplier<SamplingRuntimeSessions> sessions) {
    this.host = host;
    this.mapper = mapper;
    this.sessions = sessions;
  }

  Batch batch(Viewer viewer) { return new Batch(viewer); }

  final class Batch {
    private record Audit(SamplingLifecycle.Head head, Map<String, Object> row) {}
    private final Map<Scope, Audit> audits = new HashMap<>();
    private final Viewer viewer;
    private final Map<Scope, Map<String, Object>> parents = new HashMap<>();

    private Batch(Viewer viewer) { this.viewer = viewer; }

    // 沿用受管状态查询的主体及归属边界。父运行查看权不能代替受管授权。
    private boolean visible(Scope scope) {
      if (viewer.validUntilMillis() <= System.currentTimeMillis()) return false;
      try {
        var policy = host.policy(scope, new Identity(viewer.actorId()));
        return viewer.tenantId().equals(policy.tenantId()) && viewer.orgId().equals(policy.orgId())
            && viewer.serviceActor().equals(policy.serviceActor()) && viewer.spaceId().equals(policy.spaceId());
      } catch (SecurityException denied) {
        return false;
      }
    }

    void include(Identity rules, Map<String, Object> row, String revision, String fingerprint) {
      var scope = new Scope(new Identity(viewer.spaceId()), rules, new Identity((String) row.get("operationId")));
      if (!visible(scope)) return;

      var parent = new LinkedHashMap<>(row);
      parent.put("graphRevision", revision);
      parent.put("planFingerprint", fingerprint);
      parents.put(scope, parent);
    }

    // 仅关联原父行。压差仍依赖自己的诊断帧，过期和未准备的父槽不补定位。
    boolean audit(Identity rules, SamplingLifecycle.Head head, Map<String, Object> row) {
      var scope = new Scope(new Identity(viewer.spaceId()), rules, new Identity(head.state().operation()));
      var owner = head.state().scope();
      if (!parents.containsKey(scope) || !viewer.tenantId().equals(owner.tenant())
          || !viewer.orgId().equals(owner.org()) || !viewer.serviceActor().equals(owner.service())
          || !viewer.spaceId().equals(owner.space()) || !scope.run().value().equals(row.get("operationId"))
          || !scope.run().value().equals(row.get("runScope")) || head.gate() == null
          || head.gate().validUntilMillis() <= System.currentTimeMillis()) return false;
      audits.put(scope, new Audit(head, row));
      return true;
    }

    void apply(List<Map<String, Object>> rows) {
      if (parents.isEmpty()) return;

      // 在远程观测完成后统一读取控制表。撤权时撤下旧机组帧，保留父生命周期和控制修订。
      var stopped = new HashMap<String, Map<String, Object>>();
      for (var control : mapper.controls(List.copyOf(parents.keySet()))) {
        var scope = new Scope(new Identity(control.space()), new Identity(control.rules()), new Identity(control.run()));
        var parent = parents.get(scope);
        if (parent == null || !visible(scope)) continue;
        var state = read(control.body().getBytes(UTF_8), State.class);
        if (state.plan() == null || !state.plan().version().value().equals(parent.get("version"))) continue;
        if (!state.interrupted()) {
          var audit = audits.get(scope);
          if (audit == null) continue;
          var runtime = sessions.get();
          if (runtime == null || !runtime.auditCurrent(scope, audit.head(), state) || !visible(scope)) continue;

          // 两种指纹含义不同。控制计划只核受管编译身份，画布定位必须取父运行原修订。
          var run = audit.head().state().run();
          audit.row().put("graphRevision", run.revision());
          audit.row().put("planFingerprint", run.fingerprint());
          continue;
        }

        parent.put("calculation", "INTERRUPTED");
        parent.put("cause", "MANAGED_INTERRUPTED");
        parent.put("managedRevision", Long.toString(state.revision()));
        boolean canStop = ((List<?>) parent.get("actions")).contains(Action.STOP);
        parent.put("actions", canStop ? List.of(Action.STOP) : List.of());
        stopped.put(control.run(), parent);
      }
      rows.removeIf(row -> stopped.containsKey(row.get("operationId")));
      rows.addAll(stopped.values());
    }
  }
}
