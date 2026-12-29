package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.SamplingReservation.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 同一固定会话的计算资源归原命令槽管理。容量独立扣减，预留不创建写者。 */
public final class RuntimeSamplingSession implements AutoCloseable {
  public record Limits(int slots, long stateBytes, long timers, long recoveryBytes) {
    public Limits {
      if (slots <= 0 || stateBytes <= 0 || timers < 0 || recoveryBytes <= 0)
        throw new IllegalArgumentException("WORKER_RUNTIME_CAPACITY");
    }
  }

  private final PreparationLedger ledger;
  private final Path workspace;
  private final PackageMaterialClient materials;
  private final Limits limits;
  private final Set<String> capabilities;
  private final RuntimeAccess.Control remote;
  private final Map<String, Held> held = new ConcurrentHashMap<>();
  private final Set<String> released = new HashSet<>();
  private final RuntimeEventSession events;
  private final ResidentPool residents;

  public RuntimeEventSession events() { return events; }

  public RuntimeSamplingSession(PreparationLedger ledger, Path workspace, PackageMaterialClient materials,
                                Limits limits, Set<String> capabilities, RuntimeAccess.Control remote) {
    this(ledger, workspace, materials, limits, capabilities, remote, java.time.Clock.systemUTC());
  }

  RuntimeSamplingSession(PreparationLedger ledger, Path workspace, PackageMaterialClient materials,
                         Limits limits, Set<String> capabilities, RuntimeAccess.Control remote,
                         java.time.Clock meterClock) {
    this(ledger, workspace, materials, limits, capabilities, remote, meterClock, 0);
  }

  public RuntimeSamplingSession(PreparationLedger ledger, Path workspace, PackageMaterialClient materials,
                                Limits limits, Set<String> capabilities, RuntimeAccess.Control remote,
                                java.time.Clock meterClock, int residentThreads) {
    this.residents = new ResidentPool(residentThreads);
    this.ledger = ledger;
    this.workspace = workspace;
    this.materials = materials;
    this.limits = limits;
    this.capabilities = Set.copyOf(capabilities);
    this.remote = Objects.requireNonNull(remote);
    this.events = new RuntimeEventSession(ledger, workspace, this.capabilities, remote, this::capacity, meterClock);
  }

  public CodecRef format(Key key) throws IOException {
    ledger.requireSampling(key.host(), key.command());
    if (!LocalSdkBinding.fingerprint(workspace).value().equals(key.host().sdkDigest()))
      throw new SecurityException("SDK_MISMATCH");
    return SamplingFrameCodec.format(key.host().sdkDigest());
  }

  private final class Held implements AutoCloseable {
    final Receipt receipt;
    final Reserve request;
    final PartitionRoutes routes;
    final List<FileProof> files = new ArrayList<>();
    final Set<Partition> partitions = new HashSet<>();
    Reservation budget;
    SamplingGraph graph;
    AutoCloseable resource;
    volatile boolean ready;
    volatile boolean active;
    volatile SamplingChannel.Start dispatched;
    volatile SamplingPump running;
    volatile ResidentJob resident;
    final ResidentPool.Admission admission = residents.new Admission();
    volatile SamplingChannel.Result result;
    SamplingPump.Checkpoint checkpoint;

    Held(Receipt receipt, Reserve request, PartitionRoutes routes, Reservation budget) {
      this.receipt = receipt;
      this.request = request;
      this.routes = routes;
      this.budget = budget;
    }

    Prepared read() throws IOException {
      if (!ready || files.size() != budget.slots()) throw new IllegalStateException("INCOMPLETE_RESTORE_GROUP");
      var origins = new ArrayList<Origin>();
      for (var file : files) origins.add(file.read());
      return new Prepared(receipt, budget, List.copyOf(origins), budget.recoveryBytes());
    }

    @Override public void close() throws Exception {
      // 先撤销本地入口，再等分区停稳。清理失败时继续占用预算，不允许新请求覆盖。
      active = false;
      ready = false;
      if (resident != null) resident.release();
      resource.close();
      held.remove(receipt.commandId(), this);
      released.add(receipt.commandId());
    }
  }

  private void capacity(Reservation request) {
    long slots = request.slots(), bytes = request.stateBytes(), timers = request.timers();
    long restore = request.recoveryBytes();
    var budgets = new ArrayList<>(events.budgets());
    held.values().forEach(item -> budgets.add(item.budget));
    for (var other : budgets) {
      slots = Math.addExact(slots, other.slots());
      bytes = Math.addExact(bytes, other.stateBytes());
      timers = Math.addExact(timers, other.timers());
      restore = Math.addExact(restore, other.recoveryBytes());
    }
    if (slots > limits.slots() || bytes > limits.stateBytes() || timers > limits.timers()
        || restore > limits.recoveryBytes()) throw new IllegalStateException("WORKER_RUNTIME_CAPACITY");
  }

  public Prepared reserve(Reserve request) throws Exception {
    var command = request.command();
    var key = new Key(request.host(), command);
    if (!format(key).equals(request.format())) throw new IllegalArgumentException("STATE_FORMAT_MISMATCH");
    var admitted = request.compile(capabilities);
    var layout = admitted.partitions();
    var scope = new PartitionRoutes.Scope(admitted.space(), new Identity(command.runScope()), request.version());
    var routes = new PartitionRoutes(Map.of(scope, layout));
    var packages = new TreeMap<String, PackageDigest>();
    admitted.graph().nodes().forEach(n -> packages.put(n.resolved().nodeId().value(), n.resolved().packageDigest()));

    long bytes = 0, timers = 0;
    var local = new ArrayList<PartitionCommit.Partition>();
    for (var stage : layout.selected().layouts()) {
      for (int i = 0; i < stage.usage().size(); i++) {
        var usage = stage.usage().get(i);
        bytes = Math.addExact(bytes, usage.stateBytes());
        timers = Math.addExact(timers, usage.timers());
        local.add(new PartitionCommit.Partition(scope.space(), scope.run(), scope.version(), stage.stageId(),
            new Identity("p" + i)));
      }
    }

    synchronized (ledger) {
      var receipt = ledger.requireSampling(request.host(), command);
      if (released.contains(command.commandId())) throw new IllegalStateException("WORKER_RUNTIME_RELEASED");
      var prior = held.get(command.commandId());
      if (prior != null) {
        if (!prior.request.equals(request)) throw new IllegalStateException("WORKER_COMMAND_CONFLICT");
        return prior.read();
      }

      var budget = new Reservation(request.host(), admitted.fingerprint(), Map.copyOf(packages),
          local.size(), bytes, timers, 0);
      capacity(budget);
      var item = new Held(receipt, request, routes, budget);
      try {
        item.graph = SamplingGraph.prepare(workspace, materials, command, admitted, routes, local);
        item.resource = item.graph;
        long restore = 0;
        for (var part : item.graph.passive.values()) {
          var file = FileProof.save(item.graph, part, request.format());
          restore = Math.addExact(restore, file.size());
          item.files.add(file);
          item.partitions.add(file.read().head().partition());
        }
        item.budget = new Reservation(request.host(), admitted.fingerprint(), budget.packages(),
            local.size(), bytes, timers, restore);
        capacity(item.budget);
        item.ready = true;
        var result = item.read();
        ledger.attachRuntime(request.host(), command, item);
        held.put(command.commandId(), item);
        return result;
      } catch (Exception | LinkageError | AssertionError failure) {
        item.ready = false;
        if (failure instanceof PreparationLedger.Unreleased pending) item.resource = pending.resource();
        if (item.resource != null) {
          try { item.resource.close(); }
          catch (Exception cleanup) {
            failure.addSuppressed(cleanup);
            ledger.attachRuntime(request.host(), command, item);
            held.put(command.commandId(), item);
          }
        }
        throw failure;
      }
    }
  }

  private Held require(Receipt receipt) {
    var item = held.get(receipt.commandId());
    if (item == null || !item.ready || !item.receipt.equals(receipt))
      throw new IllegalStateException("WORKER_RUNTIME_REQUIRED");
    return item;
  }

  public Prepared origins(Key key) throws IOException {
    synchronized (ledger) {
      return require(ledger.requireSampling(key.host(), key.command())).read();
    }
  }

  public Receipt release(Key key) throws Exception {
    synchronized (ledger) {
      var receipt = ledger.requireSampling(key.host(), key.command());
      ledger.releaseRuntime(key.host(), key.command());
      released.add(receipt.commandId());
      return receipt;
    }
  }

  /** 所有分区都以原槽、同一控制适配器、实际回读的零态和独立实时许可建链后，才交付整图。 */
  public SamplingGraph activate(Receipt receipt, Collection<RuntimeSamplingStage.Binding> bindings) throws Exception {
    // 接管日志会反查控制端，不能占用整机命令锁。关闭方先撤 ready，再与 graph.activate 互斥。
    var item = require(receipt);
    synchronized (item) {
      require(receipt);
      if (item.active) throw new IllegalStateException("GRAPH_ALREADY_BOUND");
      var local = new LinkedHashMap<PartitionCommit.Partition, RuntimeSamplingStage.Binding>();
      for (var binding : bindings) {
        var id = RuntimeSamplingStage.address(binding.journal().current().head().partition());
        if (local.put(id, binding) != null) throw new IllegalArgumentException("GRAPH_ASSIGNMENT_MISMATCH");
      }
      if (!local.keySet().equals(item.graph.passive.keySet()))
        throw new IllegalArgumentException("GRAPH_ASSIGNMENT_MISMATCH");
      for (var origin : item.read().origins()) {
        var binding = local.get(RuntimeSamplingStage.address(origin.head().partition()));
        binding.journal().requireSession(receipt, control, origin.head(), binding.archive());
      }
      try {
        item.graph.activate(item.routes, local);
        item.active = true;
        require(receipt);
        return item.graph;
      } catch (Exception | LinkageError | AssertionError failure) {
        item.active = false;
        if (item.resident == null) item.ready = false;
        throw failure;
      }
    }
  }

  /** 回调不持命令锁。日志接管可以查证在途项，未激活时不能登记任何新的计算。 */
  private final RuntimeAccess.Control control = new RuntimeAccess.Control() {
    private Held permit(Receipt receipt, Authority owner) {
      var item = require(receipt);
      if (owner.permitId() == null || owner.unresolved() != null
          || !item.partitions.contains(owner.head().partition()) || !item.request.format().equals(owner.stateFormat())
          || !owner.nextPositions().keySet().equals(Set.of(new Identity("input"))))
        throw new SecurityException("PARTITION_DENIED");
      return item;
    }

    public void check(Receipt receipt, Authority owner) {
      permit(receipt, owner);
      remote.check(receipt, owner);
      permit(receipt, owner);
    }
    public void register(Receipt receipt, Authority owner, RuntimeCommit frame) {
      var item = permit(receipt, owner);
      if (!item.active || item.graph.closed()) throw new SecurityException("GRAPH_NOT_ACTIVE");
      remote.register(receipt, owner, frame);
    }
    public void settle(Receipt receipt, Authority owner, Lookup proof) {
      permit(receipt, owner);
      remote.settle(receipt, owner, proof);
    }
    public Optional<Attempt> latest(Receipt receipt, Authority owner) {
      permit(receipt, owner);
      return remote.latest(receipt, owner);
    }
    public Optional<Attempt> original(Receipt receipt, Authority owner, Boundary candidate) {
      permit(receipt, owner);
      return remote.original(receipt, owner, candidate);
    }
    public boolean deliveryChecksCurrent() { return remote.deliveryChecksCurrent(); }
    public void checkDelivery(Receipt receipt, Authority owner, long epoch, PackageDigest bindings) {
      if (permit(receipt, owner).graph.closed()) throw new SecurityException("GRAPH_NOT_ACTIVE");
      remote.checkDelivery(receipt, owner, epoch, bindings);
      if (permit(receipt, owner).graph.closed()) throw new SecurityException("GRAPH_NOT_ACTIVE");
    }
  };

  /** 只接受控制端登记的完整原派发。查证和停领不能启动，旧代晚到不能影响新代。 */
  public SamplingChannel.ResidentReceipt resident(SamplingChannel.Start start, SamplingPump.Local local,
                                                  SamplingChannel.Action action) {
    var item = require(start.receipt());
    if (action == SamplingChannel.Action.VALIDITY || !start.storage().continuous()
        || !item.request.host().equals(start.host())
        || start.until() <= System.currentTimeMillis()
        || !ledger.requireSampling(start.host(), item.request.command()).equals(item.receipt))
      throw new SecurityException("WORKER_SESSION_DENIED");
    remote.segment(start);

    synchronized (item) {
      require(start.receipt());
      item.admission.check(start);
      var prior = item.resident;
      if (prior != null && start.equals(item.dispatched)) {
        if (action == SamplingChannel.Action.QUIESCE) prior.stop();
        return prior.receipt();
      }
      if (action == SamplingChannel.Action.READ || action == SamplingChannel.Action.QUIESCE)
        throw new IllegalStateException("CHANNEL_RESULT_UNKNOWN");

      SamplingPump.Checkpoint checkpoint;
      if (action == SamplingChannel.Action.START && prior == null && item.dispatched == null
          && start.segment().number() == 1) {
        checkpoint = null;
      } else if (action == SamplingChannel.Action.REOPEN && prior != null
          && item.dispatched.reopen(prior.read()).equals(start)) {
        checkpoint = prior.stopped();
      } else throw new IllegalStateException("CHANNEL_GENERATION_CONFLICT");

      int targets = Math.toIntExact(start.writers().stream().filter(w -> w.deliveryEpoch() > 0).count());
      // 与父槽关闭仅互斥本地安装。实际取包、日志接管和回调不在账本锁中执行。
      synchronized (ledger) {
        require(start.receipt());
        var group = item.admission.accept(start, targets);
        var job = new ResidentJob(start, group);
        item.resident = job;
        item.dispatched = start;
        job.launch(() -> {
          require(start.receipt());
          remote.segment(start);
          if (checkpoint != null) {
            item.active = false;
            item.graph.detach();
          }
          return new SamplingPump(this, workspace, local, item.request, item.routes, start, checkpoint);
        });
        return job.receipt();
      }
    }
  }

  @Override public void close() throws InterruptedException {
    held.values().forEach(item -> {
      var job = item.resident;
      if (job != null) job.stop();
    });
    residents.close();
  }

  /** 接管只锁本次运行，父槽撤销经实时回调生效。未知结果只保留原派发，不重新开写者。 */
  public SamplingChannel.Result advance(SamplingChannel.Start start, SamplingPump.Local local) throws Exception {
    if (start.storage().continuous()) throw new SecurityException("WORKER_SESSION_DENIED");
    var item = require(start.receipt());
    synchronized (item) {
      require(start.receipt());
      if (!item.request.host().equals(start.host()) || start.until() <= System.currentTimeMillis()
          || !ledger.requireSampling(start.host(), item.request.command()).equals(item.receipt))
        throw new SecurityException("WORKER_SESSION_DENIED");
      item.admission.check(start);
      if (item.resident != null) throw new SecurityException("WORKER_SESSION_DENIED");
      if (start.segment() != null) remote.segment(start);
      if (item.dispatched != null) {
        if (item.result == null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
        if (item.dispatched.equals(start)) return item.result;
        if (item.dispatched.segment() == null || !item.dispatched.next(item.result).equals(start))
          throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");

        item.active = false;
        item.graph.detach();
      } else if (start.segment() != null && start.segment().number() != 1) {
        throw new IllegalStateException("CHANNEL_PREFIX_REQUIRED");
      }

      // 同一父槽只允许一轮写者。关日志失败也保留未知，禁止按新段重领。
      item.dispatched = start;
      item.result = null;
      SamplingChannel.Result result;
      try (var pump = new SamplingPump(this, workspace, local, item.request, item.routes, start, item.checkpoint)) {
        item.running = pump;
        try {
          result = pump.run();
          if (start.segment() != null) item.checkpoint = pump.checkpoint(result);
        } finally {
          item.running = null;
        }
      }
      item.result = result;
      return result;
    }
  }

  /** 原派发的只读查证。不抢占执行锁，不启动泵，未到、在途或关账失败均没有可签收结果。 */
  public Optional<SamplingChannel.Result> completed(SamplingChannel.Start start) {
    var item = require(start.receipt());
    if (start.storage().continuous() || start.segment() == null || !item.request.host().equals(start.host())
        || start.until() <= System.currentTimeMillis()
        || !ledger.requireSampling(start.host(), item.request.command()).equals(item.receipt))
      throw new SecurityException("WORKER_SESSION_DENIED");

    remote.segment(start);
    var result = item.result;
    if (result == null || !start.equals(item.dispatched) || !start.digest().equals(result.request()))
      return Optional.empty();

    if (item != require(start.receipt()) || !item.active || start.until() <= System.currentTimeMillis())
      throw new SecurityException("WORKER_SESSION_DENIED");
    return Optional.of(result);
  }

  /** 不等 advance 的整轮锁。仅固定父槽、原派发和仍然有效的子槽可读取临时索引。 */
  public SamplingChannel.Snapshot observe(SamplingChannel.Start start) {
    var item = require(start.receipt());
    if (!item.request.host().equals(start.host()) || start.until() <= System.currentTimeMillis()
        || !ledger.requireSampling(start.host(), item.request.command()).equals(item.receipt))
      throw new SecurityException("WORKER_SESSION_DENIED");

    var pump = item.running;
    if (item.dispatched != null && !item.dispatched.equals(start))
      throw new SecurityException("WORKER_SESSION_DENIED");
    if (pump == null || !item.active) return empty(start);
    var snapshot = pump.observe();

    if (item != require(start.receipt()) || !item.active || item.running != pump
        || start.until() <= System.currentTimeMillis()) return empty(start);
    return snapshot;
  }

  private SamplingChannel.Snapshot empty(SamplingChannel.Start start) {
    return new SamplingChannel.Snapshot(start.digest(), 0, System.currentTimeMillis(), List.of());
  }

  void checkValidity(SamplingChannel.Start start) {
    require(start.receipt());
    remote.segment(start);
    require(start.receipt());
  }

  public RuntimeAccess.Control control() { return control; }
}
