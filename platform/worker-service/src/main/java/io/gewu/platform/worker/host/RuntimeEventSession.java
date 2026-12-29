package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.EventChannel.*;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.commit.RuntimeAccess;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** 事件分区与采样分区共用机器预算和原命令槽。预留只保存零态，不签发也不打开任何写者。 */
public final class RuntimeEventSession {
  private final PreparationLedger ledger;
  private final java.time.Clock meterClock;
  private final Path workspace;
  private final Set<String> capabilities;
  private final RuntimeAccess.Control control;
  private final Consumer<SamplingReservation.Reservation> capacity;
  private final Map<String, Held> held = new HashMap<>();
  private final Set<String> released = new HashSet<>();

  RuntimeEventSession(PreparationLedger ledger, Path workspace, Set<String> capabilities, RuntimeAccess.Control control,
                      Consumer<SamplingReservation.Reservation> capacity, java.time.Clock meterClock) {
    this.meterClock = Objects.requireNonNull(meterClock);
    this.ledger = ledger;
    this.workspace = workspace;
    this.capabilities = capabilities;
    this.control = control;
    this.capacity = capacity;
  }

  List<SamplingReservation.Reservation> budgets() {
    return held.values().stream().map(item -> item.budget).toList();
  }

  private static Key requirePlan(Key key, Identity rule) {
    if (!key.command().plan().rules().equals(rule)) throw new SecurityException("CHANNEL_SCOPE_MISMATCH");
    return key;
  }

  public CodecRef alarmFormat(Key key) throws IOException { return formatOf(requirePlan(key, AlarmPlan.RULE)); }
  public CodecRef meterFormat(Key key) throws IOException { return formatOf(requirePlan(key, MeterPlan.RULE)); }
  public CodecRef powerFormat(Key key) throws IOException { return formatOf(requirePlan(key, PowerPlan.RULE)); }
  public CodecRef format(Key key) throws IOException { return formatOf(requirePlan(key, EventPlan.RULE)); }

  private CodecRef formatOf(Key key) throws IOException {
    ledger.event(key.host(), key.command());
    if (!LocalSdkBinding.fingerprint(workspace).value().equals(key.host().sdkDigest()))
      throw new SecurityException("SDK_MISMATCH");
    return EventStateCodec.format(key.host().sdkDigest());
  }

  record Seed(CodecRef format, Image state, List<BusinessKey> keys) {}
  record FileProof(Path file, int size, PackageDigest expected) {
    Origin read() throws IOException {
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("EVENT_RESTORE_GAP");
      byte[] bytes;
      try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
        bytes = input.readNBytes(size + 1);
      }
      if (bytes.length != size || !PackageDigest.ofBytes(bytes).equals(expected)) throw new IOException("EVENT_RESTORE_GAP");
      var seed = WorkerPreparationCodec.read(bytes, Seed.class);
      if (!digest(seed).equals(expected)) throw new IOException("EVENT_RESTORE_GAP");
      var head = new Boundary(seed.state().partition(), 0, 0, expected);
      var checkpoint = digest(seed.state());
      var cells = seed.keys().stream().map(key -> new Cell(key, digest(List.of(checkpoint, key, List.of())))).toList();
      return new Origin(head, Map.of("input", 0L), seed.format(), checkpoint,
          digest(List.of("inbox", head, List.of())), digest(List.of("delivery", head, List.of())), cells);
    }
  }

  /** 事件计划共享同一命令、预算和恢复组。原请求仍完整保留用于幂等比较。 */
  private record Plan(Key key, Identity version, CodecRef format, Reserve window, AlarmChannel.Reserve alarm,
                      MeterChannel.Reserve meter, PowerChannel.Reserve power) {
    WorkerPreparation.IdentityProof host() { return key.host(); }
    WorkerPreparation.Command command() { return key.command(); }
  }

  private final class Held implements AutoCloseable {
    final Plan request;
    final Receipt receipt;
    final EventPackages packages;
    final LogicalPartitionPlan layout;
    final OperatorPlanAdmission.Compiled compiled;
    final List<FileProof> files = new ArrayList<>();
    final PassiveOperatorLoader.OwnedPreparation resources;
    final SamplingReservation.Reservation budget;
    volatile boolean closed;
    Start dispatched;
    AlarmChannel.Start alarmDispatched;
    EventChannel.Result result;
    AlarmChannel.Result alarmResult;
    MeterChannel.Start meterDispatched;
    MeterChannel.Result meterResult;
    PowerChannel.Start powerDispatched;
    boolean powerCommitted;
    PowerOutbox powerOutbox;

    Held(Plan request, Receipt receipt, OperatorPlanAdmission.Compiled admission,
         EventPackages packages, SamplingReservation.Reservation budget) throws IOException {
      this.request = request;
      this.receipt = receipt;
      this.packages = packages;
      this.budget = budget;
      compiled = admission;
      layout = admission.partitions();
      resources = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory(workspace, "event-origins-"));
    }

    Prepared read() throws IOException {
      if (closed || files.size() != budget.slots()) throw new IllegalStateException("INCOMPLETE_RESTORE_GROUP");
      var origins = new ArrayList<Origin>();
      for (var file : files) origins.add(file.read());
      var reservation = new Reservation(request.host(), budget.fingerprint(), budget.packages(), budget.slots(),
          budget.stateBytes(), budget.timers(), budget.recoveryBytes());
      return new Prepared(receipt, reservation, List.copyOf(origins), budget.recoveryBytes());
    }

    @Override public void close() throws Exception {
      // 先让在途轮询和提交失权，再等本次运行释放包实例。运行线程不得反向持有命令锁。
      closed = true;
      synchronized (this) {
        if (powerOutbox != null) powerOutbox.close();
        resources.close();
        held.remove(receipt.commandId(), this);
        released.add(receipt.commandId());
      }
    }
  }

  public Prepared reserve(Reserve request) throws Exception {
    var key = new Key(request.host(), request.command());
    if (!format(key).equals(request.format())) throw new IllegalArgumentException("STATE_FORMAT_MISMATCH");
    return reserve(new Plan(key, request.version(), request.format(), request, null, null, null), request.compile(capabilities));
  }

  public Prepared reserve(AlarmChannel.Reserve request) throws Exception {
    var key = new Key(request.host(), request.command());
    if (!alarmFormat(key).equals(request.format())) throw new IllegalArgumentException("STATE_FORMAT_MISMATCH");
    return reserve(new Plan(key, request.version(), request.format(), null, request, null, null), request.compile(capabilities));
  }

  public Prepared reserve(MeterChannel.Reserve request) throws Exception {
    var key = new Key(request.host(), request.command());
    if (!meterFormat(key).equals(request.format())) throw new IllegalArgumentException("STATE_FORMAT_MISMATCH");
    return reserve(new Plan(key, request.version(), request.format(), null, null, request, null), request.compile(capabilities));
  }
  public Prepared reserve(PowerChannel.Reserve request) throws Exception {
    var key = new Key(request.host(), request.command());
    if (!powerFormat(key).equals(request.format())) throw new IllegalArgumentException("STATE_FORMAT_MISMATCH");
    return reserve(new Plan(key, request.version(), request.format(), null, null, null, request), request.compile(capabilities));
  }

  private Prepared reserve(Plan request, OperatorPlanAdmission.Compiled admitted) throws Exception {
    var command = request.command();
    var materials = new TreeMap<String, PackageDigest>();
    var seeds = new ArrayList<byte[]>();
    long bytes = 0, timers = 0, restore = 0;
    for (var spec : admitted.graph().nodes()) {
      var node = spec.resolved();
      var id = node.nodeId();
      materials.put(id.value(), node.packageDigest());
      var stage = admitted.partitions().selected().layouts().stream()
          .filter(s -> s.stageId().equals(id)).findFirst().orElseThrow();
      if (stage.usage().size() != 1) throw new SecurityException("PARTITION_DENIED");
      bytes = Math.addExact(bytes, stage.usage().get(0).stateBytes());
      timers = Math.addExact(timers, stage.usage().get(0).timers());
      var partition = new Partition(admitted.space(), new Identity(command.runScope()), request.version(), id,
          new Identity("p0"));
      var keys = stage.assignments().stream().map(a -> new BusinessKey(node.requirements().partition().keyDomain(),
          a.key())).sorted(Comparator.comparing(k -> k.value().value())).toList();
      var seed = bytes(new Seed(request.format(),
          new Image(admitted.fingerprint(), partition, List.of(), null, 0, List.of()), keys));
      restore = Math.addExact(restore, seed.length);
      seeds.add(seed);
    }

    synchronized (ledger) {
      var receipt = ledger.eventReceipt(request.host(), command);
      if (released.contains(command.commandId())) throw new IllegalStateException("WORKER_RUNTIME_RELEASED");
      var prior = held.get(command.commandId());
      if (prior != null) {
        if (!prior.request.equals(request)) throw new IllegalStateException("WORKER_COMMAND_CONFLICT");
        return prior.read();
      }
      var budget = new SamplingReservation.Reservation(request.host(), admitted.fingerprint(), Map.copyOf(materials),
          seeds.size(), bytes, timers, restore);
      capacity.accept(budget);
      var item = new Held(request, receipt, admitted, ledger.event(request.host(), command), budget);
      ledger.attachEvent(request.host(), command, item);
      held.put(command.commandId(), item);
      try {
        for (var seed : seeds) {
          var file = item.resources.file(".seed");
          Files.write(file, seed, StandardOpenOption.WRITE, StandardOpenOption.SYNC, LinkOption.NOFOLLOW_LINKS);
          item.files.add(new FileProof(file, seed.length, PackageDigest.ofBytes(seed)));
        }
        return item.read();
      } catch (Exception failure) {
        try { ledger.releaseEvent(request.host(), command); }
        catch (Exception cleanup) { failure.addSuppressed(cleanup); }
        throw failure;
      }
    }
  }

  private Held require(Receipt receipt) {
    var item = held.get(receipt.commandId());
    if (item == null || item.closed || !item.receipt.equals(receipt))
      throw new IllegalStateException("WORKER_RUNTIME_REQUIRED");
    return item;
  }

  public Prepared origins(Key key) throws IOException { return readOrigins(requirePlan(key, EventPlan.RULE)); }
  public Prepared alarmOrigins(Key key) throws IOException { return readOrigins(requirePlan(key, AlarmPlan.RULE)); }
  public Prepared meterOrigins(Key key) throws IOException { return readOrigins(requirePlan(key, MeterPlan.RULE)); }
  public Prepared powerOrigins(Key key) throws IOException { return readOrigins(requirePlan(key, PowerPlan.RULE)); }

  private Prepared readOrigins(Key key) throws IOException {
    synchronized (ledger) {
      return require(ledger.eventReceipt(key.host(), key.command())).read();
    }
  }

  public Receipt release(Key key) throws Exception { return releasePlan(requirePlan(key, EventPlan.RULE)); }
  public Receipt releaseAlarm(Key key) throws Exception { return releasePlan(requirePlan(key, AlarmPlan.RULE)); }
  public Receipt releaseMeter(Key key) throws Exception { return releasePlan(requirePlan(key, MeterPlan.RULE)); }
  public Receipt releasePower(Key key) throws Exception { return releasePlan(requirePlan(key, PowerPlan.RULE)); }

  private Receipt releasePlan(Key key) throws Exception {
    synchronized (ledger) {
      var receipt = ledger.eventReceipt(key.host(), key.command());
      ledger.releaseEvent(key.host(), key.command());
      released.add(receipt.commandId());
      return receipt;
    }
  }

  public EventChannel.Result advance(Start start, SamplingPump.Local local) throws Exception {
    Held item;
    synchronized (ledger) {
      item = require(start.receipt());
      if (item.request.window() == null) throw new SecurityException("CHANNEL_SCOPE_MISMATCH");
      ledger.eventReceipt(start.host(), item.request.command());
    }
    synchronized (item) {
      Runnable live = () -> {
        if (item.closed || System.currentTimeMillis() >= start.until())
          throw new SecurityException("FENCED_WRITER");
      };
      live.run();
      control.event(start);
      if (item.dispatched != null) {
        if (!item.dispatched.equals(start) || item.result == null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
        for (var writer : start.writers()) control.check(item.receipt, writer.authority());
        live.run();
        return item.result;
      }
      var pump = new EventPump(workspace, item.request.window(), item.layout, item.packages, item.read(), start, local,
          control, live);
      item.dispatched = start;
      item.result = pump.run();
      return item.result;
    }
  }

  /** 同一槽只接受完全相同的派发。只读查证不接管日志，未知原提交只在显式同号推进时恢复。 */
  public PowerChannel.Result power(PowerChannel.Start start, SamplingPump.Local local, boolean execute) throws Exception {
    Held item;
    synchronized (ledger) {
      item = require(start.receipt());
      if (item.request.power() == null) throw new SecurityException("CHANNEL_SCOPE_MISMATCH");
      ledger.eventReceipt(start.host(), item.request.command());
    }
    synchronized (item) {
      Runnable live = () -> {
        if (item.closed || System.currentTimeMillis() >= start.until()) throw new SecurityException("FENCED_WRITER");
      };
      live.run();
      if (item.powerDispatched != null && !start.equals(item.powerDispatched))
        throw new IllegalStateException("WORKER_COMMAND_CONFLICT");
      if (!execute && item.powerDispatched == null) throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
      boolean advance = execute && !item.powerCommitted;
      var pump = new PowerPump(workspace, item.request.power(), item.compiled, item.packages, item.read(),
          start, local, control, live, advance);
      item.powerOutbox = pump.bind(item.powerOutbox, execute);
      if (advance) {
        item.powerDispatched = start;
        pump.advance();
      }
      var result = pump.lookup();
      if (advance) item.powerCommitted = true;
      if (execute && item.powerOutbox != null) {
        item.powerOutbox.publish();
        result = pump.lookup();
      }
      return result;
    }
  }

  public AlarmChannel.Result advance(AlarmChannel.Start start, SamplingPump.Local local) throws Exception {
    Held item;
    synchronized (ledger) {
      item = require(start.receipt());
      if (item.request.alarm() == null) throw new SecurityException("CHANNEL_SCOPE_MISMATCH");
      ledger.eventReceipt(start.host(), item.request.command());
    }
    synchronized (item) {
      Runnable live = () -> {
        if (item.closed || System.currentTimeMillis() >= start.until())
          throw new SecurityException("FENCED_WRITER");
      };
      live.run();
      control.alarm(start);
      if (item.alarmDispatched != null) {
        if (!item.alarmDispatched.equals(start) || item.alarmResult == null)
          throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
        for (var writer : start.writers()) control.check(item.receipt, writer.authority());
        live.run();
        return item.alarmResult;
      }
      var pump = new AlarmPump(workspace, item.request.alarm(), item.layout, item.packages, item.read(), start, local,
          control, live);
      item.alarmDispatched = start;
      item.alarmResult = pump.run();
      return item.alarmResult;
    }
  }

  public MeterChannel.Result advance(MeterChannel.Start start, SamplingPump.Local local) throws Exception {
    Held item;
    synchronized (ledger) {
      item = require(start.receipt());
      if (item.request.meter() == null) throw new SecurityException("CHANNEL_SCOPE_MISMATCH");
      ledger.eventReceipt(start.host(), item.request.command());
    }
    synchronized (item) {
      Runnable live = () -> {
        if (item.closed || System.currentTimeMillis() >= start.until())
          throw new SecurityException("FENCED_WRITER");
      };
      live.run();
      control.meter(start);
      if (item.meterDispatched != null) {
        if (!item.meterDispatched.equals(start) || item.meterResult == null)
          throw new IllegalStateException("QUERY_ORIGINAL_COMMIT");
        for (var writer : start.writers()) control.check(item.receipt, writer.authority());
        live.run();
        return item.meterResult;
      }
      var pump = new MeterPump(workspace, item.request.meter(), item.compiled, item.packages, item.read(), start, local,
          control, live, meterClock);
      item.meterDispatched = start;
      item.meterResult = pump.run();
      return item.meterResult;
    }
  }
}
