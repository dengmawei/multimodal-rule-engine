package io.gewu.platform.workbench.graph.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.graph.domain.GraphSaveStore;
import java.util.Objects;
import org.slf4j.LoggerFactory;

/** 服务身份驱动的保存责任扫描。 */
public final class GraphSaveRecovery {
  private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(GraphSaveRecovery.class);
  private final GraphSaveStore store;
  private final GraphSaveCoordinator coordinator;
  private final String serviceActor;
  private final int pageSize;
  private String after;

  public GraphSaveRecovery(GraphSaveStore store, GraphSaveCoordinator coordinator, String serviceActor, int pageSize) {
    this.store = Objects.requireNonNull(store);
    this.coordinator = Objects.requireNonNull(coordinator);
    this.serviceActor = new Identity(serviceActor).value();
    if (pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("graph recovery page must contain 1 to 100 items");
    this.pageSize = pageSize;
  }

  public synchronized void runPage() {
    var page = store.pendingIds(serviceActor,after,pageSize);
    int unknown = 0;
    for (String operationId : page) {
      if (Thread.currentThread().isInterrupted()) return;
      try {
        coordinator.reconcile(operationId);
      } catch (RuntimeException failure) {
        // 保留持久原状态。游标继续前进，避免一个远端未知结果阻塞其他保存。
        unknown++;
      }
      after = operationId;
    }
    // 进程重启或扫到末尾均从头开始。持久状态裁决幂等，游标只用于公平遍历。
    if (page.size() < pageSize) after = null;
    if (unknown > 0) LOG.warn("GRAPH_SAVE_RECOVERY_INCOMPLETE count={}",unknown);
  }
}
