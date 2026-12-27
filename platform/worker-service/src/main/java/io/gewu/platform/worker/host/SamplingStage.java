package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import io.gewu.platform.worker.host.PartitionScheduler.*;
import io.gewu.platform.worker.ingress.*;

import java.util.*;
import java.util.function.Consumer;

/** 单个逻辑分区。先接入权威来源，再以本对象作为计算日志 Access，最后恢复并注册到共享调度池。 */
public final class SamplingStage implements PartitionJournal.Access, IngressTarget.Source {
  record Address(Identity node, Identity key) {}
  record Tick(Identity key, long at) {}

  /** 执行池只交换不可变候选。输出策略的已提交时刻与最近值一起决定下一次动作，无独立易失游标。 */
  public static final class State {
    final Map<Address, Change> cells;
    final Tick next;
    final List<Tick> ticks;
    State(Map<Address, Change> cells, List<Tick> ticks) {
      this.cells = Map.copyOf(cells);
      this.ticks = List.copyOf(ticks);
      this.next = ticks.isEmpty() ? null : ticks.get(0);
    }
  }

  public record Projection(PartitionProjection.Mirror mirror, java.util.concurrent.Executor executor, long maxLag) {}

  private final Permit permit;
  private final Boundary start;
  private final Consumer<Permit> authorize;
  private final SamplingKernel kernel;
  private IngressTarget.Source source;
  private IngressTarget cursor;
  private PartitionScheduler<State> pool;
  private volatile boolean stopped;

  SamplingStage(Permit permit, Boundary start, Consumer<Permit> authorize, SamplingKernel kernel) {
    this.permit = permit;
    this.start = start;
    this.authorize = authorize;
    this.kernel = kernel;
  }

  public Permit permit() { return permit; }
  public Boundary start() { return start; }
  public Role role() { return kernel.role(); }

  public synchronized void connect(IngressRun ingress, MultiRoleSnapshot assets) {
    if (stopped || source != null) throw new IllegalStateException("GRAPH_ALREADY_BOUND");
    kernel.attach(assets);
    attach(ingress);
  }

  public synchronized void connect(StageInbox inbox) {
    if (role() == Role.SOURCE) throw new IllegalArgumentException("GRAPH_INBOX_MISMATCH");
    attach(inbox);
  }

  private void attach(IngressTarget.Source input) {
    if (stopped || source != null) throw new IllegalStateException("GRAPH_ALREADY_BOUND");
    input.requireTarget(permit.partition());
    source = input;
  }

  @Override public void requireWriter(Permit actual) {
    if (stopped || !permit.equals(actual)) throw new SecurityException("GRAPH_PERMIT_REVOKED");
    authorize.accept(actual);
  }

  @Override public void requireAccess() {
    requireWriter(permit);
    source.requireAccess();
  }

  @Override public void requireTarget(Partition target) {
    if (!permit.partition().equals(target)) throw new IllegalArgumentException("GRAPH_TARGET_MISMATCH");
    requireAccess();
    source.requireTarget(target);
  }

  @Override public Optional<Event> input(Partition target, long position) {
    requireTarget(target);
    var item = source.input(target, position);
    return role() == Role.SOURCE ? item : item.map(kernel.topology::project);
  }

  /** 与入队使用同一投影。事务复核只读取已接管的不可变输入，不能持有上游日志锁。 */
  @Override public void requireAccepted(PartitionBatch batch) {
    requireTarget(batch.writer().partition());
    for (var step : batch.steps()) {
      if (step.kind() == Kind.TIMER) continue;
      var expected = input(permit.partition(), step.position()).orElseThrow();
      if (!expected.source().equals(step.source()) || !expected.trigger().equals(step.trigger()))
        throw new IllegalStateException("GRAPH_SOURCE_CONFLICT");
    }
  }

  /** 先查证原尝试，再核对检查点及其后完整前缀。恢复不调用业务包，不重新派发已提交的交接或交付。 */
  public synchronized PartitionProjection register(PartitionScheduler<State> scheduler, Quota quota,
                                                    PartitionJournal journal, Checkpoint proof, byte[] checkpoint,
                                                    Optional<Attempt> original, Consumer<PartitionBatch> retain,
                                                    Projection config) {
    requireAccess();
    if (pool != null || !start.equals(journal.start()) || !SamplingGraph.VERSION.equals(journal.stateVersion()))
      throw new IllegalStateException("GRAPH_JOURNAL_MISMATCH");
    original.ifPresent(attempt -> {
      if (journal.lookup(attempt).outcome() == Outcome.UNKNOWN)
        throw new IllegalStateException("GRAPH_QUERY_REQUIRED");
    });
    var target = new IngressTarget(this, permit, journal);
    var projection = new PartitionProjection(journal, permit, proof, checkpoint,
        config.mirror(), config.executor(), config.maxLag());
    scheduler.registerRecovered(projection, snapshot -> kernel.restore(snapshot.cells()), quota, this::apply, retain);
    pool = scheduler;
    cursor = target;
    return projection;
  }

  /** 由宿主在交接线程轮询，即使没有输入也调用。周期分区按接管时刻归并，同刻已接管输入优先。 */
  public synchronized Optional<Admission> advance(long now) {
    requireAccess();
    var status = pool.status(permit);
    if (status.phase() == Phase.UNKNOWN || status.phase() == Phase.FAILED || status.cancelling()
        || status.phase() == Phase.RETIRED) return Optional.of(Admission.STOPPED);
    if (kernel.period > 0) {
      if (status.phase() != Phase.IDLE) return Optional.of(Admission.FULL);
      var next = status.committed().next;
      var position = status.head().nextPosition();
      if (next != null && next.at() <= now
          && input(permit.partition(), position).map(kernel.topology::clock).orElse(Long.MAX_VALUE) > next.at())
        return Optional.of(pool.offerClock(permit, status.committed(), kernel.timer(position, next)));
    }
    return cursor.offer(pool);
  }

  private Candidate<State> apply(State previous, Event event) {
    requireAccess();
    var work = kernel.evaluate(previous, event, null);
    var downstream = role() == Role.SINK ? List.<StageInput>of()
        : kernel.topology.send(work.reading(), event.trigger(), work.produced());
    return new Candidate<>(work.state(), new Step(event.position(), event.kind(), event.trigger(), event.source(),
        work.changes(), work.points(), downstream, work.deliveries()));
  }

  synchronized void requireStopped() {
    if (pool == null) return;
    var phase = pool.status(permit).phase();
    if (phase != Phase.CANCELLED && phase != Phase.RETIRED && phase != Phase.UNKNOWN)
      throw new IllegalStateException("GRAPH_PARTITION_BUSY");
  }

  synchronized void stop() { stopped = true; }
}
