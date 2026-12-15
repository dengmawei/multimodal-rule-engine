package testplugin;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.sdk.ConfigView;
import io.gewu.platform.sdk.InputContracts;
import io.gewu.platform.sdk.NodeRequirements;
import io.gewu.platform.sdk.OperatorPlanner;
import io.gewu.platform.sdk.PortDescriber;
import io.gewu.platform.sdk.PortShape;
import io.gewu.platform.sdk.ResolveContext;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.ValidationResult;
import java.util.LinkedHashMap;
import java.util.Set;

/** 迁移联验使用点时间入口。设备计数与最大值仍由原 S2 算子处理，既有示例包保持原时间契约。 */
public final class PointDeviceStatisticsPlanner implements OperatorPlanner, PortDescriber {
  private final DeviceStatisticsPlanner sample = new DeviceStatisticsPlanner();

  @Override
  public ValidationResult validateConfig(ConfigView config) {
    return sample.validateConfig(config);
  }

  @Override
  public PortShape describePorts(ConfigView config) {
    return sample.describePorts(config);
  }

  @Override
  public ResolvedNode resolve(ResolveContext context, ConfigView config, InputContracts inputs) {
    var original = sample.resolve(context, config, inputs);
    var outputs = new LinkedHashMap<String, EventContract>();
    original.outputContracts().forEach((port, event) -> {
      var prior = event.timeSemantics();
      var precision = new EventContract.TimeSemantics(prior.domain(), prior.field(),
          NodeRequirements.Time.POINT_EVENT_TIME_QUANTUM_NANOS, prior.businessTimeFields());
      outputs.put(port, new EventContract(event.contractId(), event.recordKinds(), event.fields(),
          event.keySemantics(), precision, event.changeSemantics(), event.qualityCodes()));
    });
    var requirements = original.requirements();
    boolean bounded = new TextValue("operator").equals(config.value().values().get("role"));
    var time = new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,
        NodeRequirements.Time.POINT_EVENT_TIME_MS_V1, false, bounded);
    var resolved = new NodeRequirements(requirements.partition(), time, requirements.orderingProfile(),
        requirements.asyncMode(), requirements.outputChanges(), requirements.publicationProfile(),
        requirements.resourceClass());
    var capabilities = bounded ? Set.of("PORT_DISCOVERY_V1", "WATERMARK_AWARE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL")
        : original.requiredCapabilities();
    return new ResolvedNode(original.nodeId(), original.operatorType(), original.packageDigest(), original.canonicalConfig(),
        original.configFingerprint(), original.portShape(), outputs, original.stateDescriptors(), resolved,
        original.fixedDependencies(), capabilities, original.diagnostics());
  }
}
