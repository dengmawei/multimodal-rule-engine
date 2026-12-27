package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.TemperatureLoad.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;

/** 独占本机 broker，生产线程不等待计算或 HTTP。单个 Worker 分区顺序提交，每批限 100 条。 */
public final class TemperatureCapacity implements PartitionJournal.Access {
  private static final int BATCH = 100;
  private static final boolean PIPELINE = Boolean.getBoolean("load.batch");
  private static final boolean PROFILE = Boolean.getBoolean("load.stages");
  private static final int INPUT_RATE = Integer.getInteger("load.rate", RATE);
  private static final int BURST = Math.min(50, INPUT_RATE / 100);
  private static final int WINDOW = 2000;
  private static final int SEGMENT = 100_000;
  private int base;
  private SchedulerKafka broker;
  private List<HttpDelivery.Route> routes;
  private final List<Pump> pumps = new ArrayList<>();
  private final String scenario;
  private final int total, seconds, cooldown;
  private final Path folder;
  private final TemperatureLoad load;
  private final Identity run = new Identity("run-" + UUID.randomUUID());
  private final Partition partition = new Partition(SPACE, run, VERSION, NODE, new Identity("p0"));
  private final Permit owner = new Permit(partition, 1, new Identity("isolated"));
  private final AtomicReference<Throwable> failure = new AtomicReference<>();
  private final AtomicInteger received = new AtomicInteger();
  private int deadlineReceived, deadlineCommitted;
  private final long[] sends;
  private final long[] receivedAt;
  private volatile int issued, committed, ackA, ackB;
  private volatile long start, finish, cutoff;
  private final long[] brokerUs = new long[60_001];
  private int consumed;
  private long bytes;
  private PartitionJournal journal;
  private Boundary predecessor;
  private KafkaBatchLog log;
  private KafkaBatchLog.Binding binding;
  private final Map<String, Long> costs = new TreeMap<>();
  private HttpDelivery http;
  private List<ReceiptPeer> peers;
  private BufferedWriter batches, receipts, curve;
  private BufferedWriter stages;

  TemperatureCapacity(String[] args) throws Exception {
    folder = Path.of(args[0]);
    scenario = args[1];
    seconds = Integer.parseInt(args[2]);
    cooldown = Integer.parseInt(args[3]);
    if (!Set.of("steady", "hot", "diagnosis", "trial").contains(scenario)
        || seconds < 1 || seconds > 3600 || cooldown < 1 || cooldown > 120)
      throw new IllegalArgumentException("invalid profile");
    total = seconds * INPUT_RATE;
    sends = new long[total];
    receivedAt = PROFILE ? new long[total / BATCH] : null;
    load = new TemperatureLoad(scenario.equals("hot"));
  }

  @Override public void requireWriter(Permit permit) { assertEquals(owner, permit); }

  @Override public void requireAccepted(PartitionBatch batch) {
    requireWriter(batch.writer());
    assertEquals(consumed, batch.predecessor().nextPosition());
    for (var step : batch.steps()) {
      assertEquals(step.position(), step.trigger().offset());
      assertEquals(load.payload((int) step.position()), new String(PartitionUpdate.decode(step.source()), UTF_8));
    }
  }

  private static long us(long nanos) { return NANOSECONDS.toMicros(nanos); }

  private void check() {
    if (failure.get() != null) throw new IllegalStateException("input failed", failure.get());
  }

  private static void until(long tick) throws InterruptedException {
    while (System.nanoTime() < tick) {
      LockSupport.parkNanos(tick - System.nanoTime());
      if (Thread.interrupted()) throw new InterruptedException();
    }
  }

  /** 同一分区按回调次序核对每个物理偏移。回调失败或断号均不得作为实收。 */
  private void produce(KafkaProducer<byte[], byte[]> producer, TopicPartition topic) {
    try {
      for (int i = 0; i < total; i++) {
        if (i % BURST == 0) {
          check();
          until(start + SECONDS.toNanos(i) / INPUT_RATE);
        }
        final int index = i;
        var body = load.payload(DEVICES + i).getBytes(UTF_8);
        bytes += body.length;
        sends[i] = System.nanoTime();
        issued = i + 1;
        producer.send(new ProducerRecord<>(topic.topic(), 0, null, body), (metadata, error) -> {
          if (error != null) failure.compareAndSet(null, error);
          else if (metadata.offset() != DEVICES + index || received.get() != index)
            failure.compareAndSet(null, new IllegalStateException("offset gap " + index));
          else {
            long now = System.nanoTime();
            if (PROFILE && (index + 1) % BATCH == 0) receivedAt[index / BATCH] = now;
            long elapsed = us(now - sends[index]);
            if (now <= finish) deadlineReceived = index + 1;
            brokerUs[(int) Math.min(elapsed / 1000, brokerUs.length - 1)]++;
            received.incrementAndGet();
          }
        });
      }
      producer.flush();
    } catch (Throwable problem) {
      failure.compareAndSet(null, problem);
    }
  }

  private static BufferedWriter csv(Path folder, String file, String header) throws IOException {
    var out = Files.newBufferedWriter(folder.resolve(file), UTF_8, StandardOpenOption.CREATE_NEW);
    out.write(header + "\n");
    out.flush();
    return out;
  }

  private synchronized void sample(String phase) throws IOException {
    int b = ackB, a = ackA, done = committed, broker = received.get(), sent = issued;
    var runtime = Runtime.getRuntime();
    curve.write(us(System.nanoTime() - start) + "," + phase + "," + sent + "," + broker + "," + done + ","
        + a + "," + b + "," + (runtime.totalMemory() - runtime.freeMemory()) + "\n");
    curve.flush();
  }

  private void monitor() {
    try {
      for (int sec = 0; sec <= seconds + cooldown; sec++) {
        until(start + SECONDS.toNanos(sec));
        sample(sec == seconds ? "deadline" : sec < seconds ? "load" : "cooldown");
      }
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
    } catch (Throwable problem) {
      failure.compareAndSet(null, problem);
    }
  }

  private Completed poll(ReceiptPeer peer) {
    return new Completed(http.poll(peer.target.targetId()).thenApply(result ->
        new Ack(result, System.nanoTime())).toCompletableFuture(), peer);
  }

  private record Ack(HttpDelivery.Result result, long time) {}
  private record Completed(CompletableFuture<Ack> pending, ReceiptPeer peer) {}

  /** 以目标实际效果和日志中的原尝试双向核账，未知结果中止本轮，禁止换号重送。 */
  private void verify(Completed call, Map<Integer, TemperatureLoad.Computed> expected, long committedAt,
                      boolean warm) throws Exception {
    verify(call.peer(), call.pending().get(30, SECONDS), expected, committedAt, warm);
  }

  private void verify(ReceiptPeer peer, Ack ack, Map<Integer, TemperatureLoad.Computed> expected,
                      long committedAt, boolean warm) throws Exception {
    var result = ack.result();
    assertEquals(HttpDelivery.Operation.PUT, result.operation());
    var progress = result.status().progress();
    assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
    var delivery = progress.delivery();
    assertEquals(peer.target, delivery.target());
    int offset = Math.toIntExact(delivery.result().trigger().offset());
    var row = Objects.requireNonNull(expected.remove(offset), "unexpected or duplicate offset");
    assertTrue(row.step().deliveries().stream().anyMatch(out -> out.delivery().equals(delivery)));
    var effect = peer.effects.get(result.attempt().effectId().value());
    assertEquals(delivery.effectId(), result.attempt().effectId());
    assertEquals(result.attempt().attemptId().value(), effect.attemptId());
    assertEquals(progress.receiptId().value(), effect.proof().receiptId());
    assertEquals(delivery.payloadDigest().value(), effect.proof().payloadDigest());
    var mean = WorkerPreparationCodec.read(effect.payload().getBytes(UTF_8), PointUpdate.Mean.class);
    assertEquals(row.step().trigger().groupId().value(), mean.groupId());
    assertEquals(row.expected(), mean.meanC());

    if (!warm) {
      int i = offset - DEVICES;
      assertEquals(peer == peers.get(0) ? ackA : ackB, i);
      receipts.write(peer.target.targetId().value() + "," + i + "," + mean.groupId() + "," + mean.meanC()
          + "," + us(sends[i] - start) + "," + us(committedAt - start) + "," + us(ack.time() - start)
          + "," + effect.proof().receiptId() + "," + effect.proof().effectId() + "\n");
      if (peer == peers.get(0)) ackA++;
      else ackB++;
    }
  }

  private record Submitted(Map<Integer, TemperatureLoad.Computed> expected, long saved) {}

  /** 两个目标分别领取已提交的计算批。只等本端回执，额度满时由提交线程背压。 */
  private final class Pump extends Thread {
    private final ReceiptPeer peer;
    private long waitNanos, joined;
    private final BlockingQueue<Submitted> ready = new ArrayBlockingQueue<>(WINDOW / BATCH + 1);

    Pump(ReceiptPeer peer) {
      super("ack-" + peer.target.targetId().value());
      this.peer = peer;
    }

    @Override public void run() {
      try {
        while (System.nanoTime() < cutoff && failure.get() == null) {
          var part = ready.poll(20, MILLISECONDS);
          if (part == null) continue;
          while (!part.expected().isEmpty() && System.nanoTime() < cutoff) {
            long before = System.nanoTime();
            var rounds = http.pollRounds(peer.target.targetId(), BATCH, 8).toCompletableFuture().get(60, SECONDS);
            waitNanos += System.nanoTime() - before;
            joined += rounds.size() - 1;
            for (var round : rounds) {
              // 下一批日志提交后才可被连续领取，核账材料可能仍在提交线程的入队途中。
              if (part.expected().isEmpty()) part = Objects.requireNonNull(ready.poll(30, SECONDS));
              for (var result : round.results()) {
                verify(peer, new Ack(result, round.completedNanos()), part.expected(), part.saved(), false);
              }
            }
          }
        }
      } catch (Throwable problem) {
        failure.compareAndSet(null, problem);
      }
    }
  }

  /** 开段后扣除授权及预热，清零或两端线程退出后再取差值，避免采到半笔事务。 */
  private void collect(int sign) {
    collect("compute", log.computation, sign);
    collect("delivery", log.delivery, sign);
    if (PROFILE) {
      costs.merge("reserveNs", log.delivery.reserveNanos * sign, Long::sum);
      costs.merge("settleNs", log.delivery.settleNanos * sign, Long::sum);
      costs.merge("combinedNs", log.delivery.combinedNanos * sign, Long::sum);
    }
  }

  private void collect(String name, KafkaBatchLog.Timing timing, int sign) {
    costs.merge(name + "Transactions", timing.transactions * sign, Long::sum);
    costs.merge(name + "Records", timing.records * sign, Long::sum);
    costs.merge(name + "Bytes", timing.bytes * sign, Long::sum);
    costs.merge(name + "CodecNs", timing.codecNanos * sign, Long::sum);
    costs.merge(name + "KafkaNs", timing.kafkaNanos * sign, Long::sum);
    costs.merge(name + "RecheckNs", timing.recheckNanos * sign, Long::sum);
  }

  /** 仅容量夹具切段。旧日志留在同一 broker，待两端逐笔核账清零才换卷，源偏移、前驱摘要和均温状态连续。 */
  private void rotate(Trace trace) throws Exception {
    long before = System.nanoTime();
    while (ackA != committed || ackB != committed) {
      check();
      if (System.nanoTime() >= cutoff) return;
      Thread.sleep(1);
    }
    if (trace != null) trace.drain = System.nanoTime() - before;
    for (var peer : peers) {
      var backlog = http.backlog(peer.target.targetId());
      assertEquals(0, backlog.outstanding());
      assertEquals(committed - base + (base == 0 ? DEVICES / MEMBERS : 0), backlog.confirmed());
      assertEquals(backlog.confirmed(), peer.effects.size());
      peer.effects.clear();
    }
    var head = journal.head();
    assertEquals(consumed, head.nextPosition());
    collect(1);
    http.close();
    assertTrue(http.awaitTermination(Duration.ofSeconds(60)));
    journal.close();
    base = committed;
    open(new Boundary(partition, 0, consumed, head.frameDigest()));
    collect(-1);
    long elapsed = System.nanoTime() - before;
    costs.merge("rotateNs", elapsed, Long::sum);
    if (trace != null) trace.rotation = elapsed;
  }

  // 供给回调与消费可以乱序观察。回调只在发送线程退出后读取，禁止用它阻塞下一批。
  private void supply() throws IOException {
    try (var file = csv(folder, "supply.csv", "first,plannedNs,firstSendNs,lastSendNs,lastCallbackNs")) {
      for (int i = 0; i < total; i += BATCH) {
        file.write(i + "," + SECONDS.toNanos(i) / INPUT_RATE + "," + (sends[i] - start)
            + "," + (sends[i + BATCH - 1] - start) + "," + (receivedAt[i / BATCH] - start) + "\n");
      }
    }
  }

  /** 消费线程填写取数与候选部分，交给唯一提交线程后不再修改。相对单调时钟以 ns 记录。 */
  private static final class Trace {
    long poll, fetched, capacity, calculated, queued, running, rotation, drain;
    final PartitionJournal.SubmitTiming submit = new PartitionJournal.SubmitTiming();
  }

  private record Candidate(List<TemperatureLoad.Computed> rows, long elapsed, Trace trace) {}

  private Candidate compute(List<String> messages, int startOffset, Trace trace) {
    long begin = System.nanoTime();
    var targets = peers.stream().map(peer -> peer.target).toList();
    var computed = new ArrayList<TemperatureLoad.Computed>();
    for (var body : messages) {
      int offset = startOffset + computed.size();
      var row = load.compute(offset, body, run, targets);
      computed.add(row);
    }
    long end = System.nanoTime();
    if (trace != null) trace.calculated = end;
    return new Candidate(computed, end - begin, trace);
  }

  private void process(Candidate candidate, boolean warm) throws Exception {
    var trace = candidate.trace();
    if (PIPELINE && !warm) {
      if (trace != null) trace.running = System.nanoTime();
      if (committed - base == SEGMENT) rotate(trace);
      if (System.nanoTime() >= cutoff) return;
    }
    long begin = System.nanoTime();
    var computed = candidate.rows();
    var first = new HashMap<Integer, TemperatureLoad.Computed>();
    for (var row : computed)
      if (!row.step().deliveries().isEmpty()) first.put(Math.toIntExact(row.step().position()), row);
    var second = new HashMap<>(first);
    var batch = new PartitionBatch(owner, predecessor, new Identity("batch-" + consumed), VERSION,
        computed.stream().map(TemperatureLoad.Computed::step).toList());
    long kafkaBefore = log.computation.kafkaNanos;
    long recheckBefore = log.computation.recheckNanos;
    long prepared = System.nanoTime();
    long computeUs = us(candidate.elapsed() + prepared - begin);
    var decision = trace == null ? journal.submit(batch) : journal.submit(batch, null, trace.submit);
    assertEquals(Outcome.COMMITTED, decision.outcome());
    predecessor = decision.attempt().result();
    long saved = System.nanoTime();
    consumed += computed.size();
    if (!warm) committed = consumed - DEVICES;
    if (!warm && saved <= finish) deadlineCommitted = committed;

    if (PIPELINE && !warm) {
      pumps.get(0).ready.add(new Submitted(first, saved));
      pumps.get(1).ready.add(new Submitted(second, saved));
      if (trace != null) {
        var t = trace.submit;
        stages.write((committed - BATCH) + "," + trace.poll + "," + (trace.fetched - start)
            + "," + trace.capacity + "," + candidate.elapsed() + "," + (trace.queued - trace.calculated)
            + "," + (trace.running - trace.queued) + "," + trace.rotation + "," + trace.drain
            + "," + (prepared - begin) + "," + (t.referenced - prepared) + "," + (t.validated - t.referenced)
            + "," + (t.prepared - t.validated) + "," + (t.acquired - t.prepared) + "," + (t.checked - t.acquired)
            + "," + (t.written - t.checked) + "," + (log.computation.kafkaNanos - kafkaBefore)
            + "," + (log.computation.recheckNanos - recheckBefore) + "," + (t.installed - t.written)
            + "," + (saved - start) + "\n");
      }
      batches.write("measure," + consumed + "," + computed.size() + "," + computeUs
          + "," + us(saved - prepared) + ",0,0," + (committed - Math.min(ackA, ackB)) + "\n");
      return;
    }

    // 正式计算头已确认，诊断和隔离回放不得推进头或触发外发。对照档不执行这两项。
    long extra = 0;
    if (!warm && (scenario.equals("diagnosis") || scenario.equals("trial"))) {
      var before = journal.head();
      if (scenario.equals("diagnosis")) load.diagnose(journal, owner, computed.get(computed.size() - 1).group());
      else load.replay(consumed - 1);
      assertEquals(before, journal.head());
      assertTrue(peers.stream().allMatch(peer -> peer.requests.isEmpty()));
      extra = us(System.nanoTime() - saved);
    }
    long drain = System.nanoTime();
    while (!first.isEmpty() && (warm || System.nanoTime() < cutoff)) {
      var a = poll(peers.get(0));
      var b = poll(peers.get(1));
      verify(a, first, saved, warm);
      verify(b, second, saved, warm);
    }
    assertEquals(first.size(), second.size());
    for (var peer : peers) {
      var backlog = http.backlog(peer.target.targetId());
      assertEquals(first.size(), backlog.outstanding());
      assertEquals(0, backlog.unknown());
      assertEquals(peer.effects.size(), backlog.confirmed());
      assertEquals(backlog.confirmed(), backlog.attempts());
      peer.requests.clear();
    }
    batches.write((warm ? "warm" : "measure") + "," + consumed + "," + computed.size() + ","
        + computeUs + "," + us(saved - prepared) + "," + extra + ","
        + us(System.nanoTime() - drain) + "," + first.size() + "\n");
    batches.flush();
    receipts.flush();
  }

  private void consume(KafkaConsumer<byte[], byte[]> reader, boolean warm) throws Exception {
    if (PIPELINE && !warm) {
      pipeline(reader);
      return;
    }
    int end = warm ? DEVICES : total + DEVICES;
    var rows = new ArrayList<String>();
    long timeout = warm ? System.nanoTime() + SECONDS.toNanos(240) : cutoff;
    while (consumed < end && System.nanoTime() < timeout) {
      check();
      for (var record : reader.poll(Duration.ofMillis(200))) {
        assertEquals(consumed + rows.size(), record.offset());
        rows.add(new String(record.value(), UTF_8));
        if (rows.size() == BATCH) {
          if (System.nanoTime() >= timeout) return;
          process(compute(rows, consumed, null), warm);
          if (System.nanoTime() >= timeout) return;
          rows.clear();
        }
      }
    }
  }

  /** 消费线程独占均温工作副本，最多提前计算一批。提交线程独占前驱和日志切换。
   * 上一批决定不明即放弃工作副本，未提交候选不能登记责任或发 HTTP。 */
  private void pipeline(KafkaConsumer<byte[], byte[]> reader) throws Exception {
    var writer = Executors.newSingleThreadExecutor();
    Future<?> pending = CompletableFuture.completedFuture(null);
    var rows = new ArrayList<String>(BATCH);
    int next = DEVICES;
    long blocked = 0;
    long polling = 0;
    try {
      while (next < DEVICES + total && System.nanoTime() < cutoff) {
        check();
        long pollingAt = System.nanoTime();
        var records = reader.poll(Duration.ofMillis(200));
        // 预热后有意留出的 1 秒不属于计量期取数等待。
        polling += Math.max(0L, System.nanoTime() - Math.max(start, pollingAt));
        for (var record : records) {
          assertEquals(next + rows.size(), record.offset());
          rows.add(new String(record.value(), UTF_8));
          if (rows.size() < BATCH) continue;

          // 在途提交也占用额度，同键热点须等两个目标都腾出完整一批。
          long before = System.nanoTime();
          var trace = PROFILE ? new Trace() : null;
          if (trace != null) {
            trace.poll = polling;
            trace.fetched = before;
          }
          polling = 0;
          while (next - DEVICES - Math.min(ackA, ackB) > WINDOW - BATCH && System.nanoTime() < cutoff) {
            check();
            if (pending.isDone()) pending.get();
            Thread.sleep(1);
          }
          long wait = System.nanoTime() - before;
          blocked += wait;
          if (trace != null) trace.capacity = wait;
          if (System.nanoTime() >= cutoff) return;
          var candidate = compute(rows, next, trace);
          pending.get();
          check();
          if (trace != null) trace.queued = System.nanoTime();
          pending = writer.submit(() -> {
            process(candidate, false);
            return null;
          });
          next += BATCH;
          rows.clear();
        }
      }
    } finally {
      writer.shutdown();
      pending.get();
      costs.put("backpressureNs", blocked);
    }
  }

  private void run(SchedulerKafka broker, TopicPartition source) throws Exception {
    var config = new HashMap<>(broker.settings());
    config.put("acks", "all");
    config.put("enable.idempotence", true);
    // 万台一小时的未压缩输入超过 1 GiB。仅压缩独占来源的传输批，日志、回执和原文核对照常执行。
    config.put("compression.type", "lz4");
    var read = new HashMap<>(broker.settings());
    read.put("enable.auto.commit", false);
    read.put("isolation.level", "read_committed");
    read.put("auto.offset.reset", "none");
    try (var producer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
         var reader = new KafkaConsumer<>(read, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      reader.assign(List.of(source));
      reader.seek(source, 0);
      var warmStart = Instant.now();
      for (int i = 0; i < DEVICES; i++)
        producer.send(new ProducerRecord<>(source.topic(), 0, null, load.payload(i).getBytes(UTF_8)));
      producer.flush();
      consume(reader, true);
      assertEquals(DEVICES, consumed);
      for (var peer : peers) assertEquals(DEVICES / MEMBERS, peer.effects.size());

      start = System.nanoTime() + SECONDS.toNanos(1);
      finish = start + SECONDS.toNanos(seconds);
      cutoff = finish + SECONDS.toNanos(cooldown);
      Files.writeString(folder.resolve("start.json"), WorkerPreparationCodec.write(Map.of(
          "warmStart", warmStart.toString(), "loadStart", Instant.now().plusSeconds(1).toString(),
          "run", run.value(), "source", source.topic(), "plan", load.digest().value(),
          "rate", INPUT_RATE, "seconds", seconds, "cooldown", cooldown, "scenario", scenario,
          "inputCompression", "lz4")));
      var observer = new Thread(this::monitor, "load-curve");
      var sender = new Thread(() -> produce(producer, source), "load-input");
      if (PIPELINE) {
        collect(-1);
        for (var peer : peers) pumps.add(new Pump(peer));
        pumps.forEach(Thread::start);
      }
      observer.start();
      sender.start();
      try {
        consume(reader, false);
        sender.join();
        check();
        until(cutoff);
        observer.join();
        check();
      } finally {
        sender.interrupt();
        observer.interrupt();
        sender.join();
        observer.join();
        for (var pump : pumps) pump.join();
        sample("final");
      }
      check();
      long end = reader.endOffsets(List.of(source)).get(source);
      assertEquals(total, received.get());
      if (PROFILE) supply();
      assertEquals(DEVICES + total, end);
      try (var histogram = csv(folder, "broker.csv", "floorMs,count")) {
        for (int i = 0; i < brokerUs.length; i++)
          if (brokerUs[i] > 0) histogram.write(i + "," + brokerUs[i] + "\n");
      }
      var results = new TreeMap<String, Object>();
      if (PIPELINE) {
        collect(1);
        results.put("deadlineReceived", deadlineReceived);
        results.put("deadlineCommitted", deadlineCommitted);
        for (var pump : pumps) {
          costs.put("poll" + pump.peer.target.targetId().value() + "Ns", pump.waitNanos);
          costs.put("joined" + pump.peer.target.targetId().value(), pump.joined);
        }
        results.put("costs", costs);
      }
      results.put("brokerEnd", end);
      results.put("bytes", bytes);
      results.put("lastSendUs", us(sends[total - 1] - start));
      results.put("committed", journal.head().nextPosition() - DEVICES);
      for (var peer : peers) {
        var backlog = http.backlog(peer.target.targetId());
        int effects = (PIPELINE ? peer.storedCount.get() : peer.effects.size()) - DEVICES / MEMBERS;
        long confirmed = base + backlog.confirmed() - (base == 0 ? DEVICES / MEMBERS : 0);
        assertEquals(peer == peers.get(0) ? ackA : ackB, confirmed);
        assertEquals(effects, confirmed);
        assertEquals(0, backlog.unknown());
        assertEquals(0, backlog.held());
        if (PIPELINE) results.put("posts" + peer.target.targetId().value(), peer.posts.get() - DEVICES / MEMBERS);
        assertEquals(committed, effects + backlog.outstanding());
        results.put(peer.target.targetId().value(), Map.of("effects", effects,
            "confirmed", confirmed, "pending", backlog.outstanding(),
            "unknown", backlog.unknown(), "held", backlog.held(), "gap", total - effects));
      }
      Files.writeString(folder.resolve("end.json"), WorkerPreparationCodec.write(results));
    }
  }

  private void open(Boundary origin) throws Exception {
    predecessor = origin;
    binding = broker.newLog();
    var settings = new HashMap<>(broker.settings());
    if (PIPELINE) {
      settings.put("compression.type", "lz4");
      settings.put("batch.size", 131072);
      settings.put("linger.ms", 0);
    }
    var batchEncoding = Boolean.getBoolean("load.reuseCanonical")
        ? KafkaBatchLog.BatchEncoding.REUSE_CANONICAL : KafkaBatchLog.BatchEncoding.STANDARD;
    log = new KafkaBatchLog(settings, binding, PIPELINE ? KafkaBatchLog.DeliveryEncoding.BLOCK
        : KafkaBatchLog.DeliveryEncoding.INDIVIDUAL, batchEncoding);
    journal = new PartitionJournal(origin, VERSION, owner, this, log);
    http = new HttpDelivery(journal, owner, (permit, target) -> {
      requireWriter(permit);
      assertTrue(routes.stream().anyMatch(r -> r.target().binding().equals(target)));
    }, routes);
    if (PIPELINE) Files.writeString(folder.resolve("segments.csv"), origin.nextPosition() + ","
        + origin.frameDigest().value() + "," + binding.log().topic() + "\n",
        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
  }

  /** 仅独立对照轮重开第一段。旧会话已关闭，第二代从同一物理前缀重建责任，禁止重发正文。 */
  private void recover(Boundary origin) throws Exception {
    assertEquals(0, base);
    assertEquals(total, ackA);
    assertEquals(total, ackB);
    var next = new Permit(partition, 2, new Identity("successor"));
    var access = new PartitionJournal.Access() {
      @Override public void requireWriter(Permit permit) { assertEquals(next, permit); }
      @Override public void requireAccepted(PartitionBatch batch) { fail("恢复轮不能提交新输入"); }
    };
    var head = predecessor;
    journal = null;
    http = null;
    long before = System.nanoTime();
    try (var reopened = KafkaBatchLog.open(broker.settings(), binding, origin, VERSION, next, access);
         var delivery = new HttpDelivery(reopened, next, (permit, target) -> {
           access.requireWriter(permit);
           assertTrue(routes.stream().anyMatch(r -> r.target().binding().equals(target)));
         }, routes)) {
      long restored = System.nanoTime();
      assertEquals(head, reopened.recoveryHead(next));
      for (var peer : peers) {
        long count = total + DEVICES / MEMBERS;
        assertEquals(new HttpDelivery.Backlog(0, 0, 0, 0, count, count), delivery.backlog(peer.target.targetId()));
        assertEquals(count, peer.effects.size());
        for (var effect : peer.effects.values()) {
          var proof = effect.proof();
          var progress = delivery.status(new Identity(proof.effectId())).progress();
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
          assertEquals(peer.target, progress.delivery().target());
          assertEquals(proof.payloadDigest(), progress.delivery().payloadDigest().value());
          assertEquals(proof.receiptId(), progress.receiptId().value());
        }
      }
      Files.writeString(folder.resolve("recovery.json"), WorkerPreparationCodec.write(Map.of(
          "nextPosition", head.nextPosition(), "batches", head.commitSeq(), "ownerEpoch", next.ownerEpoch(),
          "openUs", us(restored - before), "proofCheckUs", us(System.nanoTime() - restored),
          "verifiedPerTarget", total + DEVICES / MEMBERS)));
    }
  }

  private void execute() throws Exception {
    try (var broker = new SchedulerKafka(); var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B");
         var timing = csv(folder, "batches.csv", "phase,nextPosition,rows,computeUs,commitUs,extraUs,deliveryUs,pending");
         var detail = csv(folder, "receipts.csv", "target,index,group,mean,sendUs,commitUs,ackUs,receipt,effect");
         var samples = csv(folder, "curve.csv", "timeUs,phase,issued,broker,committed,A,B,heapBytes");
         var profile = PROFILE ? csv(folder, "stages.csv",
             "first,pollNs,fetchedNs,capacityNs,candidateNs,previousNs,executorNs,rotationNs,drainNs,"
             + "assembleNs,referenceNs,entryNs,codecNs,lockNs,validateNs,writeNs,kafkaNs,recheckNs,installNs,savedNs")
             : null) {
      int transactionSegmentBytes = Integer.getInteger("load.transactionSegmentBytes", 512 * 1024 * 1024);
      broker.start(transactionSegmentBytes);
      Files.writeString(folder.resolve("broker.json"), WorkerPreparationCodec.write(
          Map.of("transactionSegmentBytes", transactionSegmentBytes)));
      batches = timing;
      curve = samples;
      receipts = detail;
      stages = profile;
      peers = List.of(a, b);
      var origin = new Boundary(partition, 0, 0, load.digest());
      this.broker = broker;
      routes = peers.stream().map(peer -> PIPELINE
          ? new HttpDelivery.Route(peer.batchClient(), WINDOW, 2 * 1024 * 1024)
          : new HttpDelivery.Route(peer.client(io.gewu.platform.worker.delivery.HttpTarget.Capability.LOOKUP, 1, 5000),
              BATCH, 65536)).toList();
      try {
        open(origin);
        run(broker, broker.newLog().log());
      } finally {
        if (http != null) {
          http.close();
          assertTrue(http.awaitTermination(Duration.ofSeconds(60)));
        }
        if (journal != null) journal.close();
      }
      if (Boolean.getBoolean("load.recover")) recover(origin);
    }
  }

  public static void main(String[] args) throws Exception { new TemperatureCapacity(args).execute(); }
}
