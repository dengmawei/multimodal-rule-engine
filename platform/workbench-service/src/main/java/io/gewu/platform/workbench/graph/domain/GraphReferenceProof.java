package io.gewu.platform.workbench.graph.domain;

import io.gewu.platform.contracts.*;
import java.util.*;

/** 远端权威事实的有界投影；只有 ACTIVE 可作为本次准备依据，不等于允许未来运行。 */
public record GraphReferenceProof(
    String referenceId,
    String spaceId,
    String graphId,
    String digest,
    String operatorType,
    long generation,
    String catalogOperationId,
    String sourceOperationId,
    String validationAttemptId,
    String state) {

  public GraphReferenceProof {
    for (String id : List.of(
        referenceId, spaceId, graphId,
        catalogOperationId, sourceOperationId, validationAttemptId)) {
      new Identity(id);
    }
    new GraphPackageBinding(digest, operatorType, generation);
    if (!Set.of("ACTIVE", "RELEASED").contains(state)) {
      throw new IllegalArgumentException("invalid reference state");
    }
  }

  public void matches(GraphSaveIntent intent, GraphSaveReference expected) {
    if (!referenceId.equals(expected.referenceId())
        || !spaceId.equals(intent.spaceId())
        || !graphId.equals(intent.graphId())
        || !digest.equals(expected.digest())
        || !operatorType.equals(expected.operatorType())
        || generation != expected.generation()) {
      throw new GraphException("GRAPH_REFERENCE_PROOF_MISMATCH", 502);
    }
    if (expected.catalogOperationId() != null
        && (!catalogOperationId.equals(expected.catalogOperationId())
            || !sourceOperationId.equals(expected.sourceOperationId())
            || !validationAttemptId.equals(expected.validationAttemptId()))) {
      throw new GraphException("GRAPH_REFERENCE_PROOF_CHANGED", 502);
    }
  }
}
