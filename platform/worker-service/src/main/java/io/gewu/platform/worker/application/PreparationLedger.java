package io.gewu.platform.worker.application;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.plan.WorkerPreparation.Command;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SamplingActivation;
import io.gewu.platform.plan.SamplingTransfer;
import java.util.concurrent.atomic.AtomicBoolean;
import io.gewu.platform.plan.SamplingPlan;
import io.gewu.platform.plan.RunDiagnostics.*;
import io.gewu.platform.plan.SamplingTrial;
import io.gewu.platform.plan.PartitionCommit.Permit;
import io.gewu.platform.worker.commit.PointStream;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.commit.PartitionJournal;
import java.util.function.Function;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.ExecutionFrame;
import io.gewu.platform.plan.TimeExecutionWork;
import io.gewu.platform.plan.TimeUnitPreparation;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.worker.host.PreparedSamplingRun;
import io.gewu.platform.worker.host.EventPackages;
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
    public AutoCloseable resource() { return resource; }
  }

  private record Slot(Receipt receipt, AutoCloseable resource, InitialUnitPreparation.Layout units) {}
  private final IdentityProof identity;
  private final int capacity;
  private final Map<String,Command> sampling = new HashMap<>();
  private final Map<String,AutoCloseable> runtime = new HashMap<>();
  private final Map<String,Map<Permit,PartitionJournal>> journals = new HashMap<>();
  private final Map<String,Frozen> transfers = new HashMap<>();
  private record Frozen(SamplingTransfer.Report report, AtomicBoolean barrier, List<PartitionJournal> logs) {}
  private final Map<String,SamplingActivation> active = new HashMap<>();
  private final Map<String, Map<String,String>> stages = new HashMap<>();
  private final Map<String, Map<String, Observation>> observations = new HashMap<>();
  private final Map<String,Slot> slots = new LinkedHashMap<>();

  public PreparationLedger(IdentityProof identity, int capacity) {
    this.identity = Objects.requireNonNull(identity);
    if (capacity<1 || capacity>4096) throw new IllegalArgumentException("WORKER_COMMAND_CAPACITY");
    this.capacity = capacity;
  }

  /** 已关闭的命令仍保留幂等回执，按实际接单条件计算余量。此读不预留资源。 */
  public synchronized int availableSlots() { return capacity - slots.size(); }

  public IdentityProof identity() { return identity; }

  /** 只绑定已经取材并完成初始单元准备的同一条正式命令，不分配第二个命令槽。 */
  public synchronized Receipt requireSampling(IdentityProof host, Command command) {
    if (!identity.equals(host)) throw new IllegalStateException("WORKER_SESSION_CHANGED");
    var current = slot(command.commandId(), command.sessionId(), command.runId(), command.digest());
    if (current == null || !Receipt.OPERATORS_PREPARED.equals(current.receipt().state())
        || !(current.resource() instanceof PreparedSamplingRun)
        || !command.equals(sampling.get(command.commandId())))
      throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    current.receipt().require(command);
    return current.receipt();
  }

  public synchronized void attachRuntime(IdentityProof host, Command command, AutoCloseable resource) {
    requireSampling(host, command);
    attachChild(command, resource);
  }

  /** 事件槽必须由同一正式命令取材且完成原单元安装。不能借用及时采样槽。 */
  public synchronized EventPackages event(IdentityProof host, Command command) {
    if (!identity.equals(host)) throw new IllegalStateException("WORKER_SESSION_CHANGED");
    var current = slot(command.commandId(), command.sessionId(), command.runId(), command.digest());
    if (current == null || current.units() == null || !Receipt.OPERATORS_PREPARED.equals(current.receipt().state())
        || !(current.resource() instanceof EventPackages packages) || !command.equals(packages.command()))
      throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    current.receipt().require(command);
    return packages;
  }

  public synchronized Receipt eventReceipt(IdentityProof host, Command command) {
    event(host, command);
    return slots.get(command.commandId()).receipt();
  }

  public synchronized void attachEvent(IdentityProof host, Command command, AutoCloseable child) {
    event(host, command);
    attachChild(command, child);
  }

  public synchronized void releaseEvent(IdentityProof host, Command command) throws Exception {
    event(host, command);
    closeRuntime(command.commandId());
  }

  private void attachChild(Command command, AutoCloseable resource) {
    if (runtime.putIfAbsent(command.commandId(), Objects.requireNonNull(resource)) != null)
      throw new IllegalStateException("WORKER_COMMAND_CONFLICT");
  }

  /** 同命令显式释放只清理子资源。关闭失败仍由父槽持有，不能丢失清理责任。 */
  public synchronized void releaseRuntime(IdentityProof host, Command command) throws Exception {
    requireSampling(host, command);
    closeRuntime(command.commandId());
  }

  private void closeRuntime(String key) throws Exception {
    var child = runtime.get(key);
    if (child != null) {
      child.close();
      runtime.remove(key);
    }
  }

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

  /** 数据通道持有日志。只接收本次已激活的真实许可，禁止覆盖和跨命令借用。 */
  public void attach(String commandId, Permit owner, PartitionJournal journal) {
    journal.recoveryHead(owner);
    synchronized (this) {
      if (!activation(commandId).permits().contains(owner)
          || journals.computeIfAbsent(commandId, ignored -> new HashMap<>()).putIfAbsent(owner, journal) != null)
        throw new IllegalStateException("PARTITION_NOT_OWNED");
    }
  }

  private void verify(SamplingTransfer.Query query) {
    if (!activation(query.active().commandId()).ack().equals(query.active()))
      throw new IllegalStateException("ACTIVATION_CHANGED");
    var ready = query.candidate();
    if (ready == null) return;
    var candidate = sampling.get(ready.commandId());
    if (candidate == null || active.containsKey(ready.commandId())
        || !candidate.runScope().equals(sampling.get(query.active().commandId()).runScope()))
      throw new IllegalStateException("TRANSFER_CANDIDATE_CHANGED");
    ready.require(candidate, slots.get(ready.commandId()).units());
  }

  /** 禁止持宿主锁等待日志。逐个封住原写入，最后再校验会话及候选，任何缺口均释放本轮屏障。 */
  public SamplingTransfer.Report boundaries(SamplingTransfer.Query query) {
    List<Permit> permits;
    List<PartitionJournal> logs;
    synchronized (this) {
      verify(query);
      var id = query.active().commandId();
      permits = activation(id).permits();
      var attached = journals.getOrDefault(id, Map.of());
      if (attached.size() != permits.size()) throw new IllegalStateException("PARTITIONS_INCOMPLETE");
      logs = permits.stream().map(attached::get).toList();
    }

    var freeze = query.candidate() == null ? null : new AtomicBoolean(true);
    try {
      var cuts = new ArrayList<SamplingTransfer.Cut>();
      for (int i = 0; i < logs.size(); i++) cuts.add(logs.get(i).cut(permits.get(i), freeze));
      var report = new SamplingTransfer.Report(query, cuts);
      synchronized (this) {
        verify(query);
        if (freeze != null && transfers.putIfAbsent(query.candidate().commandId(),
            new Frozen(report, freeze, logs)) != null) throw new IllegalStateException("TRANSFER_PENDING");
        return report;
      }
    } catch (RuntimeException failure) {
      if (freeze != null) freeze.set(false);
      throw failure;
    }
  }

  /** 被动装配不允许领数。相同会话的同一命令只能安装一套完整许可，关闭后迟到的请求不可复活。 */
  public SamplingActivation.Ack activate(SamplingActivation request) {
    var key = request.ready().commandId();
    Frozen frozen;
    synchronized (this) {
      if (request.equals(active.get(key))) return activation(key).ack();
      validateActivation(request);
      frozen = transfers.get(key);
      if (frozen == null && request.transferDigest() != null) throw new IllegalStateException("TRANSFER_NOT_FOUND");
      if (frozen == null) return install(request);
      var report = frozen.report();
      verify(report.query());
      var original = activation(report.query().active().commandId());
      if (!original.stateOrigins(sampling.get(original.ready().commandId()).plan()).equals(request.origins())
          || !report.digest().equals(request.transferDigest()) || !request.ready().equals(report.query().candidate())
          || report.cuts().size() != request.permits().size()
          || !activation(report.query().active().commandId()).outputs().equals(request.outputs()))
        throw new IllegalStateException("TRANSFER_MISMATCH");
      for (int i = 0; i < report.cuts().size(); i++) {
        var next = request.permits().get(i);
        var cut = report.cuts().get(i);
        if (next.ownerEpoch() != cut.owner().ownerEpoch() + 1) throw new IllegalStateException("TRANSFER_MISMATCH");
        SamplingTransfer.resume(cut.head(), next.partition());
      }
    }

    var attached = new HashMap<Permit,PartitionJournal>();
    for (int i = 0; i < frozen.logs.size(); i++) {
      var permit = request.permits().get(i);
      var log = frozen.logs.get(i);
      log.transfer(frozen.barrier, frozen.report.cuts().get(i), permit);
      attached.put(permit, log);
    }

    synchronized (this) {
      if (request.equals(active.get(key))) return activation(key).ack();
      validateActivation(request);
      if (frozen != transfers.get(key)) throw new IllegalStateException("TRANSFER_NOT_FOUND");
      var ack = install(request);
      journals.put(key, attached);
      active.remove(frozen.report.query().active().commandId());
      transfers.remove(key);
      frozen.barrier.set(false);
      return ack;
    }
  }

  private void validateActivation(SamplingActivation request) {
    var key = request.ready().commandId();
    var command = sampling.get(key);
    if (command == null || !identity.equals(request.host())) throw new IllegalStateException("WORKER_OPERATORS_NOT_PREPARED");
    request.verify(command, slots.get(key).units(), System.currentTimeMillis());
  }

  private SamplingActivation.Ack install(SamplingActivation request) {
    var key = request.ready().commandId();
    var command = sampling.get(key);
    stages.computeIfAbsent(key, ignored -> {
      var mapping = new HashMap<String,String>();
      SamplingPlan.compile(command.plan()).nodes().forEach(n -> mapping.put(n.nodeId(), n.stageId()));
      return Map.copyOf(mapping);
    });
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
    return current.outputs().stream().filter(out -> out.stage().equals(owner.partition().stageId())
        && current.routes(owner, out.point().assetId()))
        .map(out -> new PointStream.Binding(out.target(), out.point(), out.binding(), out.node(),
            out.field(), validMillis, Set.copyOf(out.upstream()))).toList();
  }

  /** 只引用宿主的原批读取器，不预取输入值。覆盖、关闭时释放引用。 */
  private record Observation(Frame frame, PartitionJournal journal, Function<PartitionBatch,SamplingTrial.Row> input) {
    PartitionBatch committed() {
      var batch = journal.committed(frame.head().commitSeq());
      if (!batch.writer().equals(frame.owner()) || !batch.reference().result().equals(frame.head()))
        throw new IllegalStateException("OBSERVATION_CHANGED");
      return batch;
    }
  }

  /** 宿主在提交确认后登记。日志归运行宿主，读取失败不关闭日志、改变提交或触发重发。 */
  public void observe(String commandId, Frame frame, PartitionJournal journal,
                      Function<PartitionBatch,SamplingTrial.Row> input) {
    var observation = new Observation(frame, journal, input);
    observation.committed();
    register(commandId, observation);
  }

  private synchronized void register(String commandId, Observation observation) {
    var frame = observation.frame();
    var grant = activation(commandId);
    if (!grant.permits().contains(frame.owner()) || frame.sampleAvailable() != (observation.input() != null)
        || frame.observedAt() > System.currentTimeMillis()
        || !frame.owner().partition().stageId().value().equals(stages.get(commandId).get(frame.nodeId())))
      throw new SecurityException("OBSERVATION_DENIED");

    var groups = observations.computeIfAbsent(commandId, ignored -> new LinkedHashMap<>());
    var prior = groups.get(frame.groupId());
    if (prior == null && groups.size() >= 128) throw new IllegalStateException("OBSERVATION_LIMIT");
    if (prior != null && (!prior.frame.owner().equals(frame.owner())
        || prior.frame.head().commitSeq() > frame.head().commitSeq()
        || prior.frame.observedAt() > frame.observedAt()
        || prior.frame.head().commitSeq() == frame.head().commitSeq() && !prior.frame.head().equals(frame.head())))
      throw new IllegalStateException("OBSERVATION_REGRESSION");
    groups.put(frame.groupId(), observation);
  }

  /** 业务值只在明确请求时读取。慢读取不持有装配锁，返回前复核许可和原帧。 */
  public Report diagnostics(Query query) {
    var id = query.activation().commandId();
    List<Observation> selected;
    synchronized (this) {
      if (!activation(id).ack().equals(query.activation())) throw new SecurityException("OBSERVATION_DENIED");
      var groups = observations.getOrDefault(id, Map.of());
      if (query.nodeId() == null) {
        selected = List.copyOf(groups.values());
      } else {
        var item = groups.get(query.groupId());
        if (item == null || item.input == null || !query.nodeId().equals(item.frame.nodeId())
            || !query.eventId().equals(item.frame.eventId()) || item.frame.validUntil() <= System.currentTimeMillis())
          throw new IllegalStateException("OBSERVATION_CHANGED");
        selected = List.of(item);
      }
    }

    // 读取概况也要确认分区未关闭。概况不解析原始输入，取样只解析所选批次。
    SamplingTrial.Row row = null;
    if (query.nodeId() == null) {
      for (var item : selected) item.journal.head();
    } else {
      var item = selected.get(0);
      row = Objects.requireNonNull(item.input.apply(item.committed()));
    }

    synchronized (this) {
      var groups = observations.getOrDefault(id, Map.of());
      if (!activation(id).ack().equals(query.activation())
          || selected.stream().anyMatch(item -> groups.get(item.frame.groupId()) != item)
          || row != null && selected.get(0).frame.validUntil() <= System.currentTimeMillis())
        throw new IllegalStateException("OBSERVATION_CHANGED");
      return new Report(query.activation(), selected.stream().map(Observation::frame).toList(), row);
    }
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
    var frozen = transfers.remove(key);
    if (frozen != null) frozen.barrier.set(false);
    journals.remove(key);
    stages.remove(key);
    observations.remove(key);
    active.remove(key);
    sampling.remove(key);
    if (prior!=null && prior.resource()!=null) {
      slots.put(key,new Slot(receipt(key,run,digest,Receipt.CLOSING),prior.resource(),null));
      // 先停止 v2 分区并释放其资源。失败时保留 CLOSING 和原资源，按同一命令重试。
      closeRuntime(key);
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
