package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * 节点解析使用的固定上下文。宿主为一次解析提供资源快照、能力集合及精确包配置绑定。
 * Planner 通过 ValidationResult 或 ResolvedNode 返回诊断。解析期间使用相同资源修订，
 * 以免目录变化导致同一配置两次求值产生不同契约。
 */
public record ResolveContext(
    Identity nodeId,
    Revision contextRevision,
    Map<Identity, ResourceSnapshot> resources,
    Set<String> availableCapabilities,
    Binding binding) {
  public ResolveContext(
      Identity nodeId, Revision contextRevision, Map<Identity, ResourceSnapshot> resources,
      Set<String> availableCapabilities) {
    this(nodeId, contextRevision, resources, availableCapabilities, null);
  }

  /** 宿主冻结的包和配置身份，Planner 可回传给 ResolvedNode，无需推测最终 ZIP 摘要。 */
  public record Binding(PackageDigest packageDigest, String operatorType, PackageDigest configFingerprint) {
    public Binding {
      Objects.requireNonNull(packageDigest);
      if (operatorType == null || operatorType.isBlank() || operatorType.length() > 1024)
        throw new IllegalArgumentException("operator type required");
      Objects.requireNonNull(configFingerprint);
    }
  }

  /** 同一次解析允许补齐宿主绑定。已有绑定时必须与本次包摘要、类型及配置指纹一致。 */
  public ResolveContext withBinding(Binding expected) {
    Objects.requireNonNull(expected);
    if (binding != null && !binding.equals(expected)) {
      throw new IllegalArgumentException("resolve binding changed");
    }

    return new ResolveContext(nodeId, contextRevision, resources, availableCapabilities, expected);
  }

  public ResolveContext {
    Objects.requireNonNull(nodeId);
    Objects.requireNonNull(contextRevision);
    resources = Map.copyOf(resources);
    resources.forEach(
        (id, snapshot) -> {
          if (!id.equals(snapshot.resourceId()))
            throw new IllegalArgumentException("resource identity mismatch");
        });
    availableCapabilities = Set.copyOf(availableCapabilities);
    availableCapabilities.forEach(Identity::new);
  }
}
