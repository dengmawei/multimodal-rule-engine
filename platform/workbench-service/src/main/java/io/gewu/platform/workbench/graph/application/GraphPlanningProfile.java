package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.json.PackagePlanningWire.Context;
import io.gewu.platform.plan.BoundedStagePlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.FixedStageRelation;
import io.gewu.platform.plan.StrictAsyncPlan;
import io.gewu.platform.sdk.*;
import java.util.*;
import java.util.stream.Collectors;

/** 工作台的受控执行能力。每项物理证明按包摘要与服务端解析后的规范化配置绑定。 */
public final class GraphPlanningProfile {
  public record Binding(String spaceId,String packageDigest,String configJson,Role role,String connectorProfile,
      String connectorDescriptorDigest,Set<String> retainedPartitionOutputs,Boolean fusionSafe,
      Boolean independentScaling,Boolean boundedSource, SamplingSnapshot samplingSnapshot) {
    public Binding(String spaceId, String packageDigest, String configJson, Role role, String connectorProfile,
        String connectorDescriptorDigest, Set<String> retainedPartitionOutputs, Boolean fusionSafe,
        Boolean independentScaling, Boolean boundedSource) {
      this(spaceId, packageDigest, configJson, role, connectorProfile, connectorDescriptorDigest,
          retainedPartitionOutputs, fusionSafe, independentScaling, boundedSource, null);
    }
  }

  /** 审批条目只固定引用，成员、属性和测点由资产方按当前身份读取。 */
  public record SamplingSnapshot(String groupId, String revision, String contentDigest) {}

  public record StateFormat(StateDescriptor.Kind kind,String codecId,String version) {}

  public record FixedRelation(String spaceId, String resourceId, String descriptionJson) {}
  public record CalendarBinding(String spaceId, String resourceId, String descriptionJson) {}
  public record LookupProvider(String spaceId, String dimensionRevision) {}

  public record Settings(String profile,Set<String> ordering,Set<String> time,Set<String> publication,
      Set<String> resourceClasses,Map<Mode,Set<String>> exchange,List<Binding> bindings,String contextRevision,
      Set<NodeRequirements.AsyncMode> asyncModes,Set<StateFormat> stateFormats,Set<EventContract.ChangeMode> changes,
      Set<TerminalMode> terminals,Set<String> keyEncodings,Boolean boundedEnd,List<FixedRelation> fixedRelations,
      List<CalendarBinding> fixedCalendars, List<LookupProvider> lookupProviders) {}

  private record Key(Identity space,PackageDigest digest,PackageDigest configuration) {}

  private final Map<Key,StagePlanner.NodeEvidence> approvals;
  private final Map<Key, AssetBindingSnapshot.SnapshotRef> sampling;

  public Collection<AssetBindingSnapshot.SnapshotRef> samplingReferences() {
    return sampling.values();
  }
  private final StagePlanner.Capabilities capabilities;
  private final Revision contextRevision;
  private final Map<Identity,Context> contexts;

  public GraphPlanningProfile(Settings settings) {
    if (settings.bindings() == null || settings.bindings().isEmpty() || settings.bindings().size() > 256)
      throw new IllegalArgumentException("bounded installation approvals required");
    var nodes = new HashMap<Key,StagePlanner.NodeEvidence>();
    var connectors = new HashSet<Identity>();
    var references = new HashMap<Key, AssetBindingSnapshot.SnapshotRef>();
    var configs = new ConfigurationJsonCodec();
    for (var binding : settings.bindings()) {
      var key = new Key(new Identity(binding.spaceId()),new PackageDigest(binding.packageDigest()),
          configs.canonicalize(binding.configJson()).fingerprint());
      var reference = binding.samplingSnapshot();
      if (reference != null) {
        references.put(key, new AssetBindingSnapshot.SnapshotRef(key.space(), new Identity(reference.groupId()),
            new Revision(reference.revision()), new PackageDigest(reference.contentDigest())));
      }
      Connector connector = null;
      if (binding.connectorProfile() != null || binding.connectorDescriptorDigest() != null) {
        connector = new Connector(new Identity(binding.connectorProfile()),new PackageDigest(binding.connectorDescriptorDigest()));
        connectors.add(connector.profile());
      }
      // 未声明优化或有界能力时按关闭处理，只在这一配置边界转换，不放宽全局 JSON 约束。
      var proof = new StagePlanner.NodeEvidence(binding.role(),connector,Boolean.TRUE.equals(binding.fusionSafe()),
          Boolean.TRUE.equals(binding.independentScaling()),optional(binding.retainedPartitionOutputs(),Set.of()),
          Boolean.TRUE.equals(binding.boundedSource()));
      if (nodes.putIfAbsent(key,proof) != null) throw new IllegalArgumentException("duplicate installation approval");
    }
    approvals = Map.copyOf(nodes);
    sampling = Map.copyOf(references);
    var exchanges = new EnumMap<Mode,Set<Identity>>(Mode.class);
    settings.exchange().forEach((mode,profiles) -> exchanges.put(mode,ids(profiles)));
    var formats = optional(settings.stateFormats(),Set.<StateFormat>of()).stream()
        .map(format -> new StagePlanner.StateFormat(format.kind(),new Identity(format.codecId()),new Revision(format.version())))
        .collect(Collectors.toUnmodifiableSet());
    capabilities = new StagePlanner.Capabilities(new Identity(settings.profile()),ids(settings.ordering()),ids(settings.time()),
        ids(settings.publication()),ids(settings.resourceClasses()),optional(settings.asyncModes(),Set.of(NodeRequirements.AsyncMode.NONE)),
        formats,optional(settings.changes(),Set.of(EventContract.ChangeMode.APPEND)),exchanges,
        optional(settings.terminals(),Set.of()),connectors,ids(optional(settings.keyEncodings(),Set.of())),
        Boolean.TRUE.equals(settings.boundedEnd()));
    contextRevision = new Revision(Objects.requireNonNullElse(settings.contextRevision(),"0"));
    var fixedRelations = Objects.requireNonNullElse(settings.fixedRelations(), List.<FixedRelation>of());
    if (fixedRelations.size() > 256 || (!fixedRelations.isEmpty()
        && !capabilities.time().contains(NodeRequirements.Time.STAGE_EXCHANGE_EVENT_TIME_MS_V1)
        && !capabilities.time().contains(NodeRequirements.Time.GRID_ALIGNMENT_EVENT_TIME_MS_V1))) {
      throw new IllegalArgumentException("GRAPH_FIXED_RELATION_PROFILE_UNSUPPORTED");
    }
    var calendars = Objects.requireNonNullElse(settings.fixedCalendars(), List.<CalendarBinding>of());
    if (calendars.size() > 256 || (!calendars.isEmpty()
        && !capabilities.time().contains(NodeRequirements.Time.INTERVAL_COVERAGE_EVENT_TIME_MS_V1)
        && !capabilities.time().contains(NodeRequirements.Time.MODE_COVERAGE_EVENT_TIME_MS_V1))) {
      throw new IllegalArgumentException("GRAPH_FIXED_CALENDAR_PROFILE_UNSUPPORTED");
    }
    var spaces = approvals.keySet().stream().map(Key::space).collect(Collectors.toUnmodifiableSet());
    var resources = new HashMap<Identity,Map<Identity,ResourceSnapshot>>();
    for (var binding : fixedRelations) {
      var space = new Identity(binding.spaceId());
      var resourceId = new Identity(binding.resourceId());
      var description = configs.canonicalize(binding.descriptionJson()).value();
      var snapshot = new ResourceSnapshot(resourceId, ResourceSnapshot.Kind.RELATION,
          FixedStageRelation.contentDigest(description), description, Set.of("read"));
      FixedStageRelation.members(snapshot);
      if (!spaces.contains(space) || resources.computeIfAbsent(space, ignored -> new HashMap<>())
          .putIfAbsent(resourceId, snapshot) != null) {
        throw new IllegalArgumentException("GRAPH_FIXED_RELATION_BINDING_INVALID");
      }
    }
    for (var binding : calendars) {
      var space = new Identity(binding.spaceId());
      var resourceId = new Identity(binding.resourceId());
      var description = configs.canonicalize(binding.descriptionJson()).value();
      var snapshot = new ResourceSnapshot(resourceId, ResourceSnapshot.Kind.CALENDAR,
          FixedCalendar.read(description).contentDigest(), description, Set.of("read"));
      BoundedStagePlan.requireCalendar(snapshot);
      if (!spaces.contains(space) || resources.computeIfAbsent(space, ignored -> new HashMap<>())
          .putIfAbsent(resourceId, snapshot) != null) {
        throw new IllegalArgumentException("GRAPH_FIXED_CALENDAR_BINDING_INVALID");
      }
    }
    // 查询地址和凭据归 Worker。规划只公开本空间获准读取的资源身份、修订与摘要。
    var providers = Objects.requireNonNullElse(settings.lookupProviders(), List.<LookupProvider>of());
    if (providers.size() > 256 || (!providers.isEmpty() && !capabilities.async().contains(NodeRequirements.AsyncMode.STRICT))) {
      throw new IllegalArgumentException("GRAPH_LOOKUP_PROFILE_UNSUPPORTED");
    }
    for (var provider : providers) {
      var space = new Identity(provider.spaceId());
      var revision = provider.dimensionRevision();
      if (!spaces.contains(space) || revision == null || !revision.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) {
        throw new IllegalArgumentException("GRAPH_LOOKUP_BINDING_INVALID");
      }
      var description = new PublicValue.ObjectValue(Map.of("dimensionRevision", new PublicValue.TextValue(revision)));
      var snapshot = new ResourceSnapshot(StrictAsyncPlan.PROVIDER, ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
          StrictAsyncPlan.providerDigest(description), description, Set.of("read"));
      if (resources.computeIfAbsent(space, ignored -> new HashMap<>()).putIfAbsent(snapshot.resourceId(), snapshot) != null) {
        throw new IllegalArgumentException("GRAPH_LOOKUP_BINDING_CONFLICT");
      }
    }

    var contextsBySpace = new HashMap<Identity,Context>();
    resources.forEach((space, snapshots) -> contextsBySpace.put(space, new Context(contextRevision, snapshots)));
    contexts = Map.copyOf(contextsBySpace);
  }

  AssetBindingSnapshot.SnapshotRef samplingReference(Identity space, String digest, String configJson) {
    return sampling.get(new Key(space, new PackageDigest(digest),
        new ConfigurationJsonCodec().canonicalize(configJson).fingerprint()));
  }

  public Context context(Identity space) {
    return contexts.getOrDefault(space, new Context(contextRevision, Map.of()));
  }

  public StagePlanner.Capabilities capabilities() { return capabilities; }

  public Map<String,StagePlanner.NodeEvidence> approved(Identity space,GraphSemanticAnalyzer.Result analysis) {
    var result = new HashMap<String,StagePlanner.NodeEvidence>();
    analysis.nodes().forEach((id,node) -> {
      var proof = approvals.get(new Key(space,node.packageDigest(),node.configFingerprint()));
      if (proof != null) result.put(id,proof);
    });
    return Map.copyOf(result);
  }

  private static Set<Identity> ids(Set<String> values) {
    return values.stream().map(Identity::new).collect(Collectors.toUnmodifiableSet());
  }

  private static <T> Set<T> optional(Set<T> values,Set<T> fallback) {
    return values == null ? fallback : values;
  }
}
