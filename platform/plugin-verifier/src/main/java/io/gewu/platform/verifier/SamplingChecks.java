package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.lang.reflect.Modifier;
import java.util.*;
import static io.gewu.platform.contracts.ManifestCapabilityRegistry.*;

/** 安装和规划共用采样组准入规则。识别能力不表示当前 Worker 已获调度权。 */
public final class SamplingChecks {
  private SamplingChecks() {}

  /** 只查类型，不调用 create 或业务回调。旧工厂不能凭清单声明获得新接口。 */
  static String factoryMismatch(Class<?> factory, VerificationRequest.SamplingBinding binding)
      throws ReflectiveOperationException {
    var entry = factory.getDeclaredAnnotation(SamplingEntry.class);
    var create = factory.getMethod("create", ResolvedNode.class, OperatorContext.class);
    var result = create.getReturnType();
    if (TimerAwareV2.class.isAssignableFrom(result)) {
      var mismatch = managedFactoryMismatch(factory, binding != null);
      if (mismatch != null) return mismatch;
    }
    boolean grouped = SamplingGroupOperator.class.isAssignableFrom(result);
    if (binding == null) return entry == null && !grouped ? null : "SAMPLING_DECLARATION_REQUIRED";
    if (entry == null || !grouped || !OperatorFactory.class.isAssignableFrom(factory)
        || Modifier.isAbstract(create.getModifiers()) || Modifier.isStatic(create.getModifiers())
        || Modifier.isAbstract(result.getModifiers()) || result.getClassLoader() != factory.getClassLoader())
      return "SAMPLING_CALLBACK_REQUIRED";
    if (!binding.packageId().equals(entry.packageId()) || !binding.packageVersion().equals(entry.packageVersion())
        || !binding.operatorType().equals(entry.operatorType()))
      return "SAMPLING_PACKAGE_MISMATCH";
    var callback = result.getMethod("onSamplingGroup", SamplingGroup.class, OutputCollector.class);
    if (Modifier.isAbstract(callback.getModifiers()) || Modifier.isStatic(callback.getModifiers())
        || callback.getReturnType() != void.class)
      return "SAMPLING_CALLBACK_REQUIRED";
    return null;
  }

  /** 规划子进程核对新组合对应的实际入口，禁止同时绑定两个到期接口。 */
  static String managedFactoryMismatch(Class<?> factory, boolean grouped) throws ReflectiveOperationException {
    var result = factory.getMethod("create", ResolvedNode.class, OperatorContext.class).getReturnType();
    if (!OperatorFactory.class.isAssignableFrom(factory) || !Operator.class.isAssignableFrom(result)
        || result.getClassLoader() != factory.getClassLoader() || Modifier.isAbstract(result.getModifiers())
        || grouped != SamplingGroupOperator.class.isAssignableFrom(result)
        || !TimerAwareV2.class.isAssignableFrom(result) || TimerAware.class.isAssignableFrom(result))
      return "MANAGED_CALLBACK_REQUIRED";
    var callback = result.getMethod("onTimerV2", TimerEventV2.class, OutputCollector.class);
    return Modifier.isAbstract(callback.getModifiers()) || Modifier.isStatic(callback.getModifiers())
        || callback.getReturnType() != void.class ? "MANAGED_CALLBACK_REQUIRED" : null;
  }

  public static String portMismatch(Identity nodeId, PortShape shape) {
    try {
      if (shape.ports().isEmpty()) return "SAMPLING_PORT_REQUIRED";
      for (var port : shape.ports()) SamplingPort.from(nodeId, port);
      return null;
    } catch (IllegalArgumentException invalid) {
      return "SAMPLING_PORT_INVALID";
    }
  }

  /** 清单、解析结果和宿主三者必须同时满足，不能把旧 KEYED_STATE 自动提升为新能力。 */
  public static String nodeMismatch(Manifest manifest, ResolvedNode node, Set<String> available) {
    var declared = deploymentRequirements(manifest);
    var requested = node.requiredCapabilities();
    if (ManagedProfile.requested(node)
        || manifest.providedCapabilities().stream().anyMatch(cap -> cap.startsWith(ManagedProfile.PREFIX))) {
      try {
        var profile = ManagedProfile.require(node, available);
        if (!manifest.providedCapabilities().contains(profile.capability())
            || !declared.contains("KEYED_STATE_V1")
            || declared.contains(SAMPLING_GROUP_V1) != requested.contains(SAMPLING_GROUP_V1)
            || !requested.containsAll(declared))
          return "MANAGED_DECLARATION_MISMATCH";
        return null;
      } catch (IllegalArgumentException invalid) {
        return invalid.getMessage();
      }
    }
    if (!declared.contains(SAMPLING_GROUP_V1)) {
      return Collections.disjoint(requested, Set.of(SAMPLING_GROUP_V1, MANAGED_VALUE_STATE_V1, BOUNDED_MAP_STATE_V1))
          ? null : "SAMPLING_DECLARATION_REQUIRED";
    }
    if (!available.containsAll(declared) || !available.containsAll(requested))
      return "SAMPLING_CAPABILITY_MISSING";
    if (!requested.contains(SAMPLING_GROUP_V1)
        || requested.stream().anyMatch(cap -> !declared.contains(cap) && !cap.equals("PORT_DISCOVERY_V1")))
      return "SAMPLING_DECLARATION_MISMATCH";

    long remaining = 16_384;
    if (node.stateDescriptors().size() > 16) return "SAMPLING_STATE_LIMIT";
    for (var state : node.stateDescriptors()) {
      var limit = state.resourceLimit();
      if (state.kind() == StateDescriptor.Kind.LIST || state.namespaceSchema() != null
          || state.cleanupPolicy().expiry() != StateDescriptor.Expiry.NONE
          || !state.codecId().value().equals("public-value-json") || !state.stateFormatVersion().value().equals("1"))
        return "SAMPLING_STATE_UNSUPPORTED";
      boolean map = state.kind() == StateDescriptor.Kind.MAP;
      if (map && state.mapKeySchema() != ValueType.Primitive.STRING) return "SAMPLING_STATE_UNSUPPORTED";
      if (limit.maximumBytes() > remaining || limit.maximumEntries() > (map ? 256 : 1))
        return "SAMPLING_STATE_LIMIT";
      remaining -= limit.maximumBytes();

      var needed = Set.of("KEYED_STATE_V1", map ? BOUNDED_MAP_STATE_V1 : MANAGED_VALUE_STATE_V1);
      if (!declared.containsAll(needed) || !requested.containsAll(needed))
        return "SAMPLING_STATE_CAPABILITY_MISSING";
    }
    return null;
  }
}
