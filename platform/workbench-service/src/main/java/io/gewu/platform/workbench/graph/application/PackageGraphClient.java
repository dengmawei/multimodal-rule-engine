package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.graph.domain.*;
import java.util.Set;

/** 包服务协议端口。未知结果不能伪装为不存在；get 仅对明确的引用不存在返回 null。 */
public interface PackageGraphClient {
  String serviceActor();
  GraphActor authorize(String userBearer,String spaceId);
  GraphReferenceProof acquire(String userBearer,GraphSaveIntent intent,GraphSaveReference reference);
  GraphReferenceProof get(GraphSaveIntent intent,GraphSaveReference reference);
  CloseProof close(GraphSaveIntent intent,GraphSaveReference reference);
  record CloseProof(String referenceId,String state) {
    public CloseProof {
      new Identity(referenceId);
      if(!Set.of("RELEASED","CLOSED_BEFORE_ACQUIRE").contains(state)) throw new IllegalArgumentException("final close proof required");
    }
  }
}
