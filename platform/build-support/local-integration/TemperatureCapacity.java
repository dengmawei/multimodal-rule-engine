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
  private final long[] sends;
  private volatile int issued, committed, ackA, ackB;
  private volatile long start, finish, cutoff;
  private final long[] brokerUs = new long[60_001];
  private int consumed;
  private long bytes;
  private PartitionJournal journal;
  private HttpDelivery http;
  private List<ReceiptPeer> peers;
  private BufferedWriter batches, receipts, curve;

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
            long elapsed = us(System.nanoTime() - sends[index]);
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
            var results = http.pollBatch(peer.target.targetId(), BATCH).toCompletableFuture().get(30, SECONDS);
            long now = System.nanoTime();
            for (var result : results) {
              verify(peer, new Ack(result, now), part.expected(), part.saved(), false);
            }
          }
        }
      } catch (Throwable problem) {
        failure.compareAndSet(null, problem);
      }
    }
  }

  /** 仅容量夹具切段。旧日志留在同一 broker，待两端逐笔核账清零才换卷，源偏移、前驱摘要和均温状态连续。 */
  private void rotate() throws Exception {
    while (ackA != committed || ackB != committed) {
      check();
      if (System.nanoTime() >= cutoff) return;
      Thread.sleep(1);
    }
    for (var peer : peers) {
      var backlog = http.backlog(peer.target.targetId());
      assertEquals(0, backlog.outstanding());
      assertEquals(committed - base + (base == 0 ? DEVICES / MEMBERS : 0), backlog.confirmed());
      assertEquals(backlog.confirmed(), peer.effects.size());
      peer.effects.clear();
    }
    var head = journal.head();
    assertEquals(consumed, head.nextPosition());
    http.close();
    assertTrue(http.awaitTermination(Duration.ofSeconds(60)));
    journal.close();
    base = committed;
    open(new Boundary(partition, 0, consumed, head.frameDigest()));
  }

  private void process(List<String> messages, boolean warm) throws Exception {
    if (PIPELINE && !warm) {
      if (committed - base == SEGMENT) rotate();
      // 同键逐笔确认时可能只腾出一个位置，下一计算批必须等到两端都能完整容纳它。
      while (committed - Math.min(ackA, ackB) > WINDOW - messages.size() && System.nanoTime() < cutoff) {
        check();
        Thread.sleep(1);
      }
      if (System.nanoTime() >= cutoff) return;
    }
    long begin = System.nanoTime();
    var targets = peers.stream().map(peer -> peer.target).toList();
    var computed = new ArrayList<TemperatureLoad.Computed>();
    var first = new HashMap<Integer, TemperatureLoad.Computed>();
    for (var body : messages) {
      int offset = consumed + computed.size();
      var row = load.compute(offset, body, run, targets);
      computed.add(row);
      if (!row.step().deliveries().isEmpty()) first.put(offset, row);
    }
    var second = new HashMap<>(first);
    var batch = new PartitionBatch(owner, journal.head(), new Identity("batch-" + consumed), VERSION,
        computed.stream().map(TemperatureLoad.Computed::step).toList());
    long prepared = System.nanoTime();
    assertEquals(Outcome.COMMITTED, journal.submit(batch).outcome());
    long saved = System.nanoTime();
    consumed += messages.size();
    if (!warm) committed = consumed - DEVICES;

    if (PIPELINE && !warm) {
      pumps.get(0).ready.add(new Submitted(first, saved));
      pumps.get(1).ready.add(new Submitted(second, saved));
      batches.write("measure," + consumed + "," + messages.size() + "," + us(prepared - begin)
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
    batches.write((warm ? "warm" : "measure") + "," + consumed + "," + messages.size() + ","
        + us(prepared - begin) + "," + us(saved - prepared) + "," + extra + ","
        + us(System.nanoTime() - drain) + "," + first.size() + "\n");
    batches.flush();
    receipts.flush();
  }

  private void consume(KafkaConsumer<byte[], byte[]> reader, boolean warm) throws Exception {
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
          process(rows, warm);
          if (System.nanoTime() >= timeout) return;
          rows.clear();
        }
      }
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
      assertEquals(DEVICES + total, end);
      try (var histogram = csv(folder, "broker.csv", "floorMs,count")) {
        for (int i = 0; i < brokerUs.length; i++)
          if (brokerUs[i] > 0) histogram.write(i + "," + brokerUs[i] + "\n");
      }
      var results = new TreeMap<String, Object>();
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
    var binding = broker.newLog();
    var settings = new HashMap<>(broker.settings());
    if (PIPELINE) {
      settings.put("compression.type", "lz4");
      settings.put("batch.size", 131072);
    }
    journal = KafkaBatchLog.open(settings, binding, origin, VERSION, owner, this);
    http = new HttpDelivery(journal, owner, (permit, target) -> {
      requireWriter(permit);
      assertTrue(routes.stream().anyMatch(r -> r.target().binding().equals(target)));
    }, routes);
    if (PIPELINE) Files.writeString(folder.resolve("segments.csv"), origin.nextPosition() + ","
        + origin.frameDigest().value() + "," + binding.log().topic() + "\n",
        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
  }

  private void execute() throws Exception {
    try (var broker = new SchedulerKafka(); var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B");
         var timing = csv(folder, "batches.csv", "phase,nextPosition,rows,computeUs,commitUs,extraUs,deliveryUs,pending");
         var detail = csv(folder, "receipts.csv", "target,index,group,mean,sendUs,commitUs,ackUs,receipt,effect");
         var samples = csv(folder, "curve.csv", "timeUs,phase,issued,broker,committed,A,B,heapBytes")) {
      int transactionSegmentBytes = Integer.getInteger("load.transactionSegmentBytes", 512 * 1024 * 1024);
      broker.start(transactionSegmentBytes);
      Files.writeString(folder.resolve("broker.json"), WorkerPreparationCodec.write(
          Map.of("transactionSegmentBytes", transactionSegmentBytes)));
      batches = timing;
      curve = samples;
      receipts = detail;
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
    }
  }

  public static void main(String[] args) throws Exception { new TemperatureCapacity(args).execute(); }
}
