package io.gewu.platform.worker.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.plan.WorkerPreparation.Command;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SamplingActivation;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.worker.commit.PointStream;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.worker.host.PreparedSamplingRun;
import io.gewu.platform.worker.commit.PartitionBatch;
import java.util.*;

/** 管理本进程实有的被动实例。控制面的持久记录独立保留重试所需命令。 */
public final class PreparationLedger implements AutoCloseable {
  @FunctionalInterface
  public interface Open { AutoCloseable run() throws Exception; }

  public interface PreparedExecution extends AutoCloseable {
    SampleRound.Result execute(SampleRound.Work work,InitialUnitPreparation.Layout layout);
  }

  public interface PreparedTimeExecution extends AutoCloseable {
    ExecutionFrame execute(TimeExecutionWork.Dispatch work, InitialUnitPreparation.Layout layout);
    TimeUnitPreparation.Ready install(TimeUnitPreparation.Dispatch copy, InitialUnitPreparation.Layout layout);
  }

  public interface PreparedAsyncExecution extends AutoCloseable {
    StartFrame start(Start work, InitialUnitPreparation.Layout layout);
    Outcome execute(Attempt work, InitialUnitPreparation.Layout layout);
    EndFrame complete(Complete work, InitialUnitPreparation.Layout layout);
    TimerFrame timer(TimerWork work, InitialUnitPreparation.Layout layout);
  }

  public record AsyncSlot(PreparedAsyncExecution execution, InitialUnitPreparation.Layout layout) {}

  public synchronized AsyncSlot async(Target target) {
    var current = slot(target.commandId(),target.sessionId(),target.runId(),target.commandDigest());
    if (current == null || current.units() == null || !(current.resource() instanceof PreparedAsyncExecution execution))
      throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    return new AsyncSlot(execution,current.units());
  }

  /** 初始化失败且实际资源尚未释放时，保留同一命令的清理责任。 */
  public static final class Unreleased extends Exception {
    private final AutoCloseable resource;
    public Unreleased(AutoCloseable resource, Throwable cause) {
      super("WORKER_PREPARATION_CLEANUP_REQUIRED",cause);
      this.resource = resource;
    }
  }

  private record Slot(Receipt receipt, AutoCloseable resource, InitialUnitPreparation.Layout units) {}
  private final IdentityProof identity;
  private final int capacity;
  private final Map<String,Command> sampling = new HashMap<>();
  private final Map<String,SamplingActivation> active = new HashMap<>();
  private final Map<String,Slot> slots = new LinkedHashMap<>();

  public PreparationLedger(IdentityProof identity, int capacity) {
    this.identity = Objects.requireNonNull(identity);
    if (capacity<1 || capacity>4096) throw new IllegalArgumentException("WORKER_COMMAND_CAPACITY");
    this.capacity = capacity;
  }

  /** 已关闭的命令仍保留幂等回执，按实际接单条件计算余量。此读不预留资源。 */
  public synchronized int availableSlots() { return capacity - slots.size(); }

  public IdentityProof identity() { return identity; }

  public synchronized Receipt prepare(String key, String session, String run, String digest, Open open) throws Exception {
    var prior = slot(key,session,run,digest);
    if (prior!=null) return prior.receipt();
    requireSpace();
    try {
      var result = new Slot(receipt(key,run,digest,Receipt.OPERATORS_PREPARED),Objects.requireNonNull(open.run()),null);
      slots.put(key,result);
      return result.receipt();
    } catch (Unreleased failure) {
      slots.put(key,new Slot(receipt(key,run,digest,Receipt.CLOSING),failure.resource,null));
      throw failure;
    }
  }

  public synchronized Receipt find(String key, String session) {
    requireSession(session);
    var slot = slots.get(new Identity(key).value());
    return slot==null ? null : slot.receipt();
  }

  public synchronized InitialUnitPreparation.Ready prepareUnits(Command command) {
    var current = slot(command.commandId(),command.sessionId(),command.runId(),command.digest());
    if (current==null || !Receipt.OPERATORS_PREPARED.equals(current.receipt().state()))
      throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    var layout = current.units();
    if (layout==null) {
      // 本会话固定无键 Unit 和直连端口，保持被动状态直到独立的运行门决定。
      layout = InitialUnitPreparation.Layout.from(command);
      slots.put(command.commandId(),new Slot(current.receipt(),current.resource(),layout));
      if (SamplingPlan.uses(command.plan())) sampling.put(command.commandId(), command);
    }
    return new InitialUnitPreparation.Ready(command.commandId(),command.sessionId(),command.digest(),layout.digest());
  }

  /** 被动装配不允许领数。相同会话的同一命令只能安装一套完整许可，关闭后迟到的请求不可复活。 */
  public synchronized SamplingActivation.Ack activate(SamplingActivation request) {
    var key = request.ready().commandId();
    var command = sampling.get(key);
    if (command == null || !identity.equals(request.host())) throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    request.verify(command, slots.get(key).units(), System.currentTimeMillis());
    var prior = active.putIfAbsent(key, request);
    if (prior != null && !prior.equals(request)) throw new IllegalStateException("WORKER_COMMAND_CONFLICT");
    return request.ack();
  }

  public synchronized SamplingActivation activation(String commandId) {
    var current = active.get(commandId);
    if (current == null || System.currentTimeMillis() >= current.validUntilMillis())
      throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    return current;
  }

  /** 点流只接收本分区的实际写点。有效期由数据通道显式提供，后续提交仍需核实实时运行门。 */
  public synchronized List<PointStream.Binding> pointBindings(String commandId, Permit owner, long validMillis) {
    var current = activation(commandId);
    if (!current.permits().contains(owner)) throw new SecurityException("EXECUTION_PERMIT_REVOKED");
    return current.outputs().stream().filter(out -> out.stage().equals(owner.partition().stageId()))
        .map(out -> new PointStream.Binding(out.target(), out.point(), out.binding(), out.node(),
            out.field(), validMillis, Set.copyOf(out.upstream()))).toList();
  }

  /** 从当前会话取冻结算子。提交前仍需按原许可复核控制决定，候选不能直接外发。 */
  public PartitionBatch.Step sample(String commandId, Permit permit, PreparedSamplingRun.Input input) {
    PreparedSamplingRun run;
    SamplingActivation grant;
    synchronized (this) {
      grant = activation(commandId);
      if (!grant.permits().contains(permit)) throw new SecurityException("EXECUTION_PERMIT_REVOKED");
      if (!(slots.get(commandId).resource() instanceof PreparedSamplingRun prepared))
        throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
      run = prepared;
    }
    return run.evaluate(grant, permit, input);
  }

  public SampleRound.Result execute(SampleRound.Work work) {
    PreparedExecution execution;
    InitialUnitPreparation.Layout layout;
    synchronized (this) {
      var current=slot(work.commandId(),work.sessionId(),work.runId(),work.commandDigest());
      if (current==null || current.units()==null || !(current.resource() instanceof PreparedExecution prepared))
        throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
      execution=prepared;
      layout=current.units();
    }
    return execution.execute(work,layout);
  }

  public ExecutionFrame executeTime(TimeExecutionWork.Dispatch dispatch) {
    PreparedTimeExecution execution;
    InitialUnitPreparation.Layout layout;
    synchronized (this) {
      var current = slot(dispatch.commandId(), dispatch.sessionId(),
          dispatch.work().round().binding().runId().value(), dispatch.commandDigest());
      if (current == null || current.units() == null || !(current.resource() instanceof PreparedTimeExecution prepared)) {
        throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
      }
      execution = prepared;
      layout = current.units();
    }
    return execution.execute(dispatch, layout);
  }

  public synchronized TimeUnitPreparation.Ready installTimeUnit(TimeUnitPreparation.Dispatch dispatch) {
    var copy = dispatch.copy();
    var current = slot(dispatch.commandId(), dispatch.sessionId(), copy.source().runId().value(), dispatch.commandDigest());
    if (current == null || current.units() == null || !(current.resource() instanceof PreparedTimeExecution prepared)) {
      throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    }
    return prepared.install(dispatch, current.units());
  }

  public synchronized Receipt close(String key, String session, String run, String digest) throws Exception {
    var prior = slot(key,session,run,digest);
    if (prior==null) requireSpace();
    active.remove(key);
    sampling.remove(key);
    if (prior!=null && prior.resource()!=null) {
      slots.put(key,new Slot(receipt(key,run,digest,Receipt.CLOSING),prior.resource(),null));
      prior.resource().close();
    }
    // 先收到关闭也保留命令墓碑，避免网络中延迟的 PREPARE 重新取得资源。
    var result = receipt(key,run,digest,Receipt.CLOSED);
    slots.put(key,new Slot(result,null,null));
    return result;
  }

  @Override public synchronized void close() throws Exception {
    Exception first = null;
    for (Slot slot : List.copyOf(slots.values())) {
      var row = slot.receipt();
      try { close(row.commandId(),row.sessionId(),row.runId(),row.commandDigest()); }
      catch (Exception failure) {
        if (first==null) first=failure;
        else first.addSuppressed(failure);
      }
    }
    if (first!=null) throw first;
  }

  private Slot slot(String key, String session, String run, String digest) {
    requireSession(session);
    new Identity(key);
    new Identity(run);
    new PackageDigest(digest);
    var slot = slots.get(key);
    if (slot!=null && (!slot.receipt().runId().equals(run) || !slot.receipt().commandDigest().equals(digest)))
      throw new IllegalStateException("WORKER_COMMAND_CONFLICT");
    return slot;
  }

  private void requireSession(String session) {
    if (!identity.sessionId().equals(session)) throw new IllegalStateException("WORKER_SESSION_CHANGED");
  }

  private void requireSpace() {
    if (slots.size()>=capacity) throw new IllegalStateException("WORKER_COMMAND_CAPACITY");
  }

  private Receipt receipt(String key,String run,String digest,String state) {
    return new Receipt(key,identity.workerId(),identity.sessionId(),run,digest,state);
  }
}
