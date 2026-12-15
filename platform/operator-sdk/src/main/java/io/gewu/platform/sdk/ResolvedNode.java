package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * Pure node declaration. Host must recheck configuration fingerprint, contracts, profiles and
 * capabilities.
 */
public record ResolvedNode(
    Identity nodeId,
    String operatorType,
    PackageDigest packageDigest,
    ConfigView canonicalConfig,
    PackageDigest configFingerprint,
    PortShape portShape,
    Map<String, EventContract> outputContracts,
    List<StateDescriptor> stateDescriptors,
    NodeRequirements requirements,
    Map<Identity, PackageDigest> fixedDependencies,
    Set<String> requiredCapabilities,
    List<Diagnostic> diagnostics,
    OperationRef asyncOperation,
    List<CodecRef> codecs) {
  public ResolvedNode(Identity nodeId, String operatorType, PackageDigest packageDigest,
      ConfigView canonicalConfig, PackageDigest configFingerprint, PortShape portShape,
      Map<String, EventContract> outputContracts, List<StateDescriptor> stateDescriptors,
      NodeRequirements requirements, Map<Identity, PackageDigest> fixedDependencies,
      Set<String> requiredCapabilities, List<Diagnostic> diagnostics) {
    this(nodeId, operatorType, packageDigest, canonicalConfig, configFingerprint, portShape,
        outputContracts, stateDescriptors, requirements, fixedDependencies,
        requiredCapabilities, diagnostics, null, List.of());
  }

  public ResolvedNode {
    Objects.requireNonNull(nodeId);
    if (operatorType == null || operatorType.length() > 1024
        || !operatorType.matches("[a-z][a-z0-9_-]*([.][a-z][a-z0-9_-]*)+"))
      throw new IllegalArgumentException("operator type requires namespace");
    Objects.requireNonNull(packageDigest);
    Objects.requireNonNull(canonicalConfig);
    Objects.requireNonNull(configFingerprint);
    Objects.requireNonNull(portShape);
    Objects.requireNonNull(requirements);
    outputContracts = Map.copyOf(outputContracts);
    Set<String> outputIds = new HashSet<>();
    for (var port : portShape.ports())
      if (port.direction() == PortContract.Direction.OUTPUT) outputIds.add(port.portId());
    if (!outputIds.equals(outputContracts.keySet()))
      throw new IllegalArgumentException("resolved output contracts must match output ports");
    for (var contract : outputContracts.values())
      if (!requirements.outputChanges().containsAll(contract.changeSemantics().modes()))
        throw new IllegalArgumentException("undeclared output change mode");
    stateDescriptors = List.copyOf(stateDescriptors);
    Set<String> names = new HashSet<>();
    for (var state : stateDescriptors) {
      if (!nodeId.equals(state.nodeId()) || !names.add(state.stateName()))
        throw new IllegalArgumentException("state owner/name mismatch");
      if (!state.keySemantics().equals(requirements.partition().keySemantics()))
        throw new IllegalArgumentException("state key semantics differ from partition declaration");
    }
    fixedDependencies = Map.copyOf(fixedDependencies);
    requiredCapabilities = Set.copyOf(requiredCapabilities);
    requiredCapabilities.forEach(Identity::new);
    diagnostics = List.copyOf(diagnostics);
    codecs = codecs == null ? List.of() : List.copyOf(codecs);
    if (asyncOperation != null && (!packageDigest.equals(asyncOperation.packageDigest())
        || requirements.asyncMode() != NodeRequirements.AsyncMode.STRICT))
      throw new IllegalArgumentException("ASYNC_OPERATION_BINDING_MISMATCH");
    if (codecs.stream().anyMatch(ref -> !packageDigest.equals(ref.packageDigest()))
        || codecs.stream().map(ref -> ref.declaration().id()).distinct().count() != codecs.size())
      throw new IllegalArgumentException("STATE_CODEC_BINDING_MISMATCH");
  }
}
