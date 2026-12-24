package io.gewu.platform.control.application;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.control.application.PartitionCoordinator.Grant;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.PartitionCommit.Boundary;
import io.gewu.platform.plan.PointAdmission.Host;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 一条已授权分区的调度决策。宿主提供允许参与的固定会话及探活客户端，按运行节拍调用。
 * 实际写权只来自控制日志。探活失败不能说明在途结果，换主后仍须按原帧查证。
 */
public final class PartitionPlacement {
  public record Worker(IdentityProof expected, Supplier<Host> probe) {
    public Worker {
      Objects.requireNonNull(expected);
      Objects.requireNonNull(probe);
    }
  }

  public record Assignment(IdentityProof target, Grant grant, Boundary head) {}
  private final PartitionCoordinator partition;
  private final List<Worker> workers;
  private final PackageDigest sdk;
  private final Set<String> capabilities;
  private final long graceNanos;
  private final LongSupplier clock;
  private Grant missing;
  private long since;

  public PartitionPlacement(PartitionCoordinator partition, Collection<Worker> workers,
      PackageDigest sdk, Set<String> capabilities, Duration grace, LongSupplier clock) {
    this.partition = Objects.requireNonNull(partition);
    this.workers = List.copyOf(workers);
    this.sdk = Objects.requireNonNull(sdk);
    this.capabilities = Set.copyOf(capabilities);
    this.graceNanos = grace.toNanos();
    this.clock = Objects.requireNonNull(clock);
    if (graceNanos <= 0 || this.workers.stream().map(w -> w.expected().workerId()).distinct().count()
        != this.workers.size()) throw new IllegalArgumentException("PARTITION_PLACEMENT_INVALID");
  }

  /** 日志中的持有者同时绑定节点、会话和 SDK，重启后同名节点不能继承旧许可。 */
  public static Identity session(IdentityProof proof) {
    var digest = PackageDigest.ofBytes(WorkerPreparationCodec.write(proof).getBytes(UTF_8));
    return new Identity("session-" + digest.value().substring(7));
  }

  /** 空结果暂停派发。槽位只用于新分配，不能因现任占用最后一个槽位而将其驱逐。 */
  public synchronized Optional<Assignment> reconcile() {
    var before = partition.placement();
    Host best = null;
    for (var worker : workers) {
      Host host;
      try {
        host = worker.probe().get();
      } catch (RunStartException failure) {
        if (!"WORKER_PREPARATION_RESULT_UNKNOWN".equals(failure.code())
            || Thread.currentThread().isInterrupted()) throw failure;
        continue;
      }
      if (!worker.expected().equals(host.identity()) || !sdk.value().equals(host.identity().sdkDigest())
          || !host.capabilities().containsAll(capabilities)) continue;

      if (before.owner() != null && before.owner().worker().equals(session(host.identity()))) {
        missing = null;
        return Optional.of(new Assignment(host.identity(), partition.retain(before), before.head()));
      }
      if (host.availableSlots() > 0 && (best == null || host.availableSlots() > best.availableSlots()
          || host.availableSlots() == best.availableSlots()
          && host.identity().workerId().compareTo(best.identity().workerId()) < 0)) best = host;
    }

    // 先暂停调度，连续失联跨过宽限期才换权。没有合格接管者时保留原许可供查证。
    if (before.owner() != null) {
      long now = clock.getAsLong();
      if (!before.owner().equals(missing)) {
        missing = before.owner();
        since = now;
        return Optional.empty();
      }
      if (now - since < graceNanos) return Optional.empty();
    }
    if (best == null) return Optional.empty();

    var target = best.identity();
    var grant = partition.assign(before.epoch(), before.head(), session(target));
    missing = null;
    return Optional.of(new Assignment(target, grant, before.head()));
  }
}
