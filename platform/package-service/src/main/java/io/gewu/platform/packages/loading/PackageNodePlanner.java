package io.gewu.platform.packages.loading;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.*;
import io.gewu.platform.packages.validation.checks.*;
import io.gewu.platform.packages.validation.configuration.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 包服务内部规划边界。端口和固定输出均源自精确包，调用者须持有有效材料使用权。 */
public final class PackageNodePlanner {
  private static final String DISCOVERY = "PORT_DISCOVERY_V1";
  private final ValidationProfile profile;
  private final TrustedPluginPolicy trust;
  private final PlanningProcess process;
  private final PlanningConfigurationNormalizer configuration;

  public PackageNodePlanner(ValidationProfile profile, TrustedPluginPolicy trust, PlanningProcess process,
      long evaluationSteps) {
    this.profile = Objects.requireNonNull(profile);
    this.trust = Objects.requireNonNull(trust);
    this.process = Objects.requireNonNull(process);
    configuration = new PlanningConfigurationNormalizer(profile,evaluationSteps);
  }

  public Session prepare(Identity space, PreparedMaterial material, ResolveContext resolveContext,
      String rawConfig, PlanningConfigurationNormalizer.Defaults defaults,
      ValidationContext context) throws IOException {
    return prepare(space, material, resolveContext, rawConfig, defaults, context, sdkDigest());
  }

  public Session prepare(Identity space, PreparedMaterial material, ResolveContext resolveContext,
      String rawConfig, PlanningConfigurationNormalizer.Defaults defaults,
      ValidationContext context, PackageDigest boundSdk) throws IOException {
    requireTrusted(space, material.digest());
    if (!sdkDigest().equals(boundSdk)) throw new IOException("PLANNING_BINDING");
    if (!profile.equals(material.profile()) || !material.staticResult().staticChecksPassed())
      throw new IOException("PLANNING_STATIC_CHECKS_REQUIRED");
    context.checkCancelled();
    var workspace = new Workspace(context.tempParent());
    try {
      var reader = new ArchiveReader();
      var raw = reader.snapshot(new PackageMaterial(material.staticResult().sourceIdentity(),material::openOriginal,
          material.digest()),workspace,profile,context);
      if (!raw.digest().equals(material.digest()) || raw.bytes() != material.byteSize())
        throw new IOException("PLANNING_MATERIAL_CHANGED");
      var archive = reader.read(raw.path(),workspace,new Budget(profile),context);
      var manifest = new ManifestJsonCodec().read(JsonDocuments.text(archive.requireFile("manifest.json"),profile));
      boolean dynamic = manifest.providedCapabilities().contains(DISCOVERY);
      PlanningDefinitionCodec.Definition definition;
      try {
        definition = new PlanningDefinitionCodec().read(JsonDocuments.text(
            archive.requireFile(manifest.definition().value()), profile), manifest.operatorType(), dynamic);
      } catch (WireException invalid) {
        var error = invalid.diagnostic();
        String code = error.code().equals("WIRE_INVALID") ? "PLANNING_DEFINITION_INVALID" : error.code();
        throw new DefinitionRejected(diagnostic(manifest.definition(), error.location().jsonPointer(), code, error.message()));
      }
      var normalized = configuration.normalize(archive,manifest.configSchema().value(),rawConfig,defaults,context);
      if (!normalized.valid()) throw new ConfigurationRejected(normalized.issues());
      List<ArchiveIndex.Entry> jars = new ArrayList<>();
      for (String name : new StructureChecker().check(archive,manifest)) jars.add(archive.requireFile(name));
      // 只给规划进程展示本包声明且当前规划器认识的整组能力，旧包持有原有能力视图。
      var available = new HashSet<>(resolveContext.availableCapabilities());
      available.removeIf(cap -> cap.startsWith(ManagedProfile.PREFIX)
          && !manifest.providedCapabilities().contains(cap));
      resolveContext = new ResolveContext(resolveContext.nodeId(), resolveContext.contextRevision(),
          resolveContext.resources(), available, resolveContext.binding());
      var request = PlanningWire.Request.discover(attempt(),material.digest(),manifest.operatorType(),
          normalized.configuration(),resolveContext,definition.fixedPorts());
      var binding = PackageDigest.ofBytes(("node-planning-v1|" + profile.description() + "|"
          + PlanningConfigurationNormalizer.PROFILE + "|" + defaults.name()).getBytes(StandardCharsets.UTF_8));
      context.checkCancelled();
      var schemas = new HashMap<PackagePath, PackageDigest>();
      for (var path : manifest.backend().extensionSchemas())
        schemas.put(path, archive.requireFile(path.value()).digest());
      return new Session(space,workspace,context,manifest,List.copyOf(jars),request,binding,boundSdk,
          definition.fixedOutputs(), Map.copyOf(schemas));
    } catch (IOException | RuntimeException | Error failure) {
      try { workspace.close(); }
      catch (IOException cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  public void requireTrusted(Identity space, PackageDigest digest) throws IOException {
    if (!trust.permits(space, digest)) throw new IOException("PLUGIN_NOT_TRUSTED");
  }

  public PackageDigest sdkDigest() throws IOException { return process.sdkDigest(); }

  static PackageDigest fingerprint(PlanningWire.Request request, PackageDigest sdk, PackageDigest profile) {
    if (request.phase() != PlanningWire.Phase.DISCOVER) throw new IllegalArgumentException();
    return PlanningFingerprint.of("installed-discovery-v1", List.of(request.profile(), request.phase(),
        request.packageDigest(), request.operatorType(), request.configJson(), request.configFingerprint(),
        request.context(), request.fixedPorts() == null ? List.of() : List.of(request.fixedPorts()), request.dynamicPorts(), sdk, profile));
  }

  public final class Session implements AutoCloseable {
    private final Identity space;
    private final Workspace workspace;
    private final ValidationContext context;
    private final Manifest manifest;
    private final List<ArchiveIndex.Entry> jars;
    private final PlanningWire.Request initial;
    private final PackageDigest profileDigest;
    private final PackageDigest sdkDigest;
    private final Map<String, EventContract> fixedOutputs;
    private final Map<PackagePath, PackageDigest> schemas;
    private PlanningWire.Response discovery;
    private boolean discoveryStarted;
    private boolean resolveStarted;
    private PlanningProcess.TerminationUnknown retained;
    private boolean closed;

    private Session(Identity space, Workspace workspace, ValidationContext context, Manifest manifest,
        List<ArchiveIndex.Entry> jars, PlanningWire.Request initial, PackageDigest profileDigest,
        PackageDigest sdkDigest, Map<String, EventContract> fixedOutputs,
        Map<PackagePath, PackageDigest> schemas) {
      this.space = space;
      this.workspace = workspace;
      this.context = context;
      this.manifest = manifest;
      this.jars = jars;
      this.initial = initial;
      this.profileDigest = profileDigest;
      this.sdkDigest = sdkDigest;
      this.fixedOutputs = fixedOutputs;
      this.schemas = schemas;
    }

    /** 只排除每次生成的尝试号。实际裁剪后的能力、固定端口和绑定均须纳入重验。 */
    public synchronized PackageDigest verifiedMaterial() throws IOException {
      available();
      requireTrusted(space, initial.packageDigest());
      if (!process.sdkDigest().equals(sdkDigest)) throw new IOException("PLANNING_BINDING");
      return fingerprint(initial, sdkDigest, profileDigest);
    }

    public synchronized PlanningWire.Response discover(Duration limit) throws IOException, InterruptedException {
      available();
      if (discovery != null) return discovery;
      if (discoveryStarted) throw new IOException("PLANNING_NEW_SESSION_REQUIRED");
      discoveryStarted = true;
      discovery = run(initial,limit);
      if (discovery.code().equals("OK") && VerificationRequest.SamplingBinding.from(manifest) != null) {
        var mismatch = SamplingChecks.portMismatch(initial.context().nodeId(), discovery.ports());
        if (mismatch != null) discovery = bindingFailure(discovery, mismatch);
      }
      if (discovery.code().equals("OK")) {
        for (var port : discovery.ports().ports()) {
          if (port.outputRule() == PortContract.OutputRule.FIXED && !fixedOutputs.containsKey(port.portId())) {
            discovery = rejected(discovery, port.portId(), "FIXED_OUTPUT_CONTRACT_REQUIRED",
                "discovered fixed output has no bundled event contract");
            break;
          }
        }
      }
      return discovery;
    }

    public String canonicalConfigJson() { return initial.configJson(); }

    public PackageDigest configFingerprint() { return initial.configFingerprint(); }

    public synchronized PlanningWire.Response resolve(InputContracts inputs, Duration limit)
        throws IOException, InterruptedException {
      available();
      if (discovery == null || !discovery.code().equals("OK")) throw new IOException("PLANNING_DISCOVERY_REQUIRED");
      if (resolveStarted) throw new IOException("PLANNING_NEW_SESSION_REQUIRED");
      resolveStarted = true;
      var response = run(initial.resolve(attempt(),discovery.ports(),inputs),limit);
      if (response.code().equals("OK")) {
        // FIXED 的完整事件契约由随包定义持有。通过通用端口校验不能覆盖该契约。
        for (var port : discovery.ports().ports())
          if (port.outputRule() == PortContract.OutputRule.FIXED
              && !fixedOutputs.get(port.portId()).equals(response.resolved().outputContracts().get(port.portId())))
            return rejected(response, port.portId(), "FIXED_OUTPUT_CONTRACT_MISMATCH",
                "resolved output differs from the bundled event contract");
        var node=response.resolved();
        var mismatch = SamplingChecks.nodeMismatch(manifest, node, initial.context().availableCapabilities());
        if (mismatch != null) return bindingFailure(response, mismatch);
        // 只使用宿主读取的原包入口和 schema 指纹，插件返回的引用必须逐项一致。
        OperationRef operation = null;
        if (node.requirements().asyncMode() == NodeRequirements.AsyncMode.STRICT
            && (manifest.requiredCapabilities().contains("STRICT_ASYNC_V1")
                || node.requiredCapabilities().contains("STRICT_ASYNC_V1"))) {
          var choices = manifest.backend().asyncOperations();
          if (choices.size() != 1)
            return bindingFailure(response, "ASYNC_OPERATION_SELECTION_REQUIRED");
          operation = OperationRef.bind(node.packageDigest(), choices.get(0), schemas);
        }
        if (node.asyncOperation() != null && !node.asyncOperation().equals(operation))
          return bindingFailure(response, "ASYNC_OPERATION_BINDING_MISMATCH");
        var codecs = new ArrayList<CodecRef>();
        for (var declaration : manifest.backend().codecs()) {
          var states = node.stateDescriptors().stream()
              .filter(state -> state.codecId().value().equals(declaration.id())).toList();
          if (states.stream().anyMatch(state -> !state.stateFormatVersion().value().equals(declaration.formatVersion())))
            return bindingFailure(response, "STATE_CODEC_FORMAT_MISMATCH");
          if (!states.isEmpty()) codecs.add(CodecRef.bind(node.packageDigest(), declaration, schemas));
        }
        if (!node.codecs().isEmpty() && !node.codecs().equals(codecs))
          return bindingFailure(response, "STATE_CODEC_BINDING_MISMATCH");
        var required=new TreeSet<>(node.requiredCapabilities());
        // 精确包与节点共同声明部署义务。仅合并部署阶段能力，页面能力仍由页面准入负责。
        boolean extraCapabilities = required.addAll(ManifestCapabilityRegistry.deploymentRequirements(manifest));
        if (extraCapabilities || operation != null || !codecs.isEmpty()) {
          var bound=new ResolvedNode(node.nodeId(),node.operatorType(),node.packageDigest(),node.canonicalConfig(),
              node.configFingerprint(),node.portShape(),node.outputContracts(),node.stateDescriptors(),node.requirements(),
              node.fixedDependencies(),required,node.diagnostics(),operation,codecs);
          return new PlanningWire.Response(response.requestDigest(),response.phase(),response.code(),null,bound,response.diagnostics());
        }
      }
      return response;
    }

    private PlanningWire.Response bindingFailure(PlanningWire.Response response, String code) {
      return new PlanningWire.Response(response.requestDigest(), response.phase(), code, null, null,
          List.of(diagnostic(new PackagePath("manifest.json"),
              code.startsWith("MANAGED_") ? "/providedCapabilities" : "/backend", code,
              "节点所需的扩展与原包入口或格式不一致")));
    }

    private PlanningWire.Response rejected(PlanningWire.Response response, String port, String code, String message) {
      return new PlanningWire.Response(response.requestDigest(), response.phase(), code, null, null,
          List.of(diagnostic(manifest.definition(), JsonDocuments.pointer("/fixedOutputContracts", port), code, message)));
    }

    private PlanningWire.Response run(PlanningWire.Request request,Duration limit)
        throws IOException, InterruptedException {
      long deadline = System.nanoTime() + limit.toNanos();
      var directory = workspace.childDirectory();
      var staged = new ArrayList<VerificationRequest.Jar>();
      for (var jar : jars) {
        context.checkCancelled();
        var name = "library-" + staged.size() + ".jar";
        Files.copy(jar.content(),directory.resolve(name));
        staged.add(new VerificationRequest.Jar(name,jar.digest(),jar.bytes()));
      }
      // 两个阶段都沿用原材料准入时的 SDK 指纹。制品替换后必须重新准备。
      var evidence = new VerificationRequest(request.attemptId(),space,request.packageDigest(),sdkDigest,
          profileDigest,manifest.backend().plannerClass(),manifest.backend().factoryClass(),staged,
          List.of(), VerificationRequest.SamplingBinding.from(manifest));
      context.checkCancelled();
      try {
        var remaining = Duration.ofNanos(deadline - System.nanoTime());
        if (remaining.isZero() || remaining.isNegative()) throw new IOException("PLANNING_DEADLINE");
        var response = process.run(directory,evidence,request,remaining);
        if (!process.sdkDigest().equals(sdkDigest)) throw new IOException("PLANNING_BINDING");
        context.checkCancelled();
        return response;
      } catch (PlanningProcess.TerminationUnknown unknown) {
        retained = unknown;
        throw unknown;
      }
    }

    private void available() throws IOException {
      if (closed || retained != null) throw new IOException("PLANNING_SESSION_UNAVAILABLE");
      context.checkCancelled();
    }

    @Override
    public synchronized void close() throws IOException {
      if (closed) return;
      if (retained != null && !retained.terminationProven()) throw new IOException("PLANNING_TERMINATION_UNKNOWN");
      workspace.close();
      closed = true;
    }
  }

  public static final class ConfigurationRejected extends IOException {
    private final List<ConfigurationSchema.Issue> issues;
    ConfigurationRejected(List<ConfigurationSchema.Issue> issues) {
      super("PLANNING_CONFIG_SCHEMA_REJECTED");
      this.issues = List.copyOf(issues);
    }
    public List<ConfigurationSchema.Issue> issues() { return issues; }
  }

  public static final class DefinitionRejected extends IOException {
    private final Diagnostic diagnostic;
    DefinitionRejected(Diagnostic diagnostic) {
      super(diagnostic.code());
      this.diagnostic = diagnostic;
    }
    public Diagnostic diagnostic() { return diagnostic; }
  }

  private static Diagnostic diagnostic(PackagePath definition, String pointer, String code, String message) {
    return new Diagnostic(code, Diagnostic.Severity.ERROR, Diagnostic.Phase.PLANNING,
        new Diagnostic.Location(definition, pointer, null), message, null, false, null);
  }

  private static Identity attempt() { return new Identity(UUID.randomUUID().toString()); }
}
