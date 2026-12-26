package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.JournalSamples.*;
import static io.gewu.platform.worker.commit.PointSubscriptionTest.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.worker.ingress.KafkaPointReader;
import io.gewu.platform.worker.ingress.backup.KafkaRawBackup;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;

/** 受控压差报文。主规则每条交付两端，另一运行独立记高压状态，下游按点接管已提交事件。 */
final class MixedCapacity {
  static final int RATE = 5000, BATCH = 20, LIMIT = 100, DELAY = 200;
  enum Profile { SINGLE, MULTI, SUBSCRIBE, BACKUP, HOT, MIXED }
  record Reading(int pump, int inlet, int outlet) {}
  final Profile profile;
  final Path output;
  final int seconds, cooldown, count;
  final long[] sent;
  final AtomicReference<Throwable> failure = new AtomicReference<>();
  final AtomicInteger accepted = new AtomicInteger();
  volatile int issued, committed, subscribed, secondary, raw;
  volatile long start;
  Identity source;
  PointStream stream;
  PointSubscription[] readers;
  Permit writer = U;
  PartitionJournal primary, high, downstream;
  HttpDelivery http;
  List<Sink> sinks;
  final Permit other = owner("high", 1);
  final int[] positions = new int[2];
  final PointStream.Binding[] points = {binding(1), binding(2)};
  final long[] saved;
  long deadline, cutoff;

  MixedCapacity(String[] args) {
    output = Path.of(args[0]);
    profile = Profile.valueOf(args[1]);
    seconds = Integer.parseInt(args[2]);
    cooldown = Integer.parseInt(args[3]);
    if (seconds < 6 || seconds > 3600 || seconds % 3 != 0 || cooldown < 1 || cooldown > 120)
      throw new IllegalArgumentException("invalid duration");
    count = RATE * seconds;
    sent = new long[count];
    saved = new long[count];
  }

  boolean enabled(Profile stage) { return profile.compareTo(stage) >= 0; }
  int pump(int i) { return i % (enabled(Profile.HOT) ? 10 : 2) == 0 ? 2 : 1; }
  int expected(int i) { return 50 + i % 71; }

  String payload(int i) {
    int inlet = 180 + i % 17;
    return "{\"pump\":" + pump(i) + ",\"inlet\":" + inlet + ",\"outlet\":" + (inlet + expected(i)) + "}";
  }

  void check() {
    if (failure.get() != null) throw new IllegalStateException("background failure", failure.get());
  }

  static void until(long time) throws InterruptedException {
    while (System.nanoTime() < time) {
      LockSupport.parkNanos(time - System.nanoTime());
      if (Thread.interrupted()) throw new InterruptedException();
    }
  }

  long us() { return NANOSECONDS.toMicros(System.nanoTime() - start); }

  BufferedWriter csv(String name, String header) throws IOException {
    var file = Files.newBufferedWriter(output.resolve(name + ".csv"), UTF_8, StandardOpenOption.CREATE_NEW);
    file.write(header + "\n");
    file.flush();
    return file;
  }

  void json(String name, Object body) throws IOException {
    Files.writeString(output.resolve(name + ".json"), WorkerPreparationCodec.write(body), StandardOpenOption.CREATE_NEW);
  }

  /** 开环定速。回调逐个核实独占分区的真实位置，不能用计划条数代替实收。 */
  void send(KafkaProducer<byte[], byte[]> producer, TopicPartition topic) {
    try {
      for (int i = 0; i < count; i++) {
        if (i % 50 == 0) {
          check();
          until(start + SECONDS.toNanos(i) / RATE);
        }
        int offset = i;
        var data = payload(i).getBytes(UTF_8);
        sent[i] = us();
        issued = i + 1;
        producer.send(new ProducerRecord<>(topic.topic(), 0, null, data), (meta, error) -> {
          if (error != null) failure.compareAndSet(null, error);
          else if (meta.offset() != offset || !accepted.compareAndSet(offset, offset + 1))
            failure.compareAndSet(null, new IllegalStateException("offset mismatch " + offset));
        });
      }
      producer.flush();
    } catch (Throwable problem) {
      failure.compareAndSet(null, problem);
    }
  }

  /** 第一个确认批携带未交付责任换代。保持点绑定和订阅游标，旧许可必须失效。 */
  void transfer() throws IOException {
    var barrier = new AtomicBoolean(true);
    var cut = primary.cut(U, barrier);
    assertEquals(2 * BATCH, cut.deliveries().size());
    var p = U.partition();
    writer = new Permit(new Partition(SPACE, p.runScope(), id("V8"), p.stageId(), p.partitionId()), 2, id("U-2"));
    primary.transfer(barrier, cut, writer);
    barrier.set(false);
    assertThrows(IllegalStateException.class, () -> primary.recoveryHead(U));
    var next = primary.cut(writer, null);
    assertEquals(cut.deliveries(), next.deliveries());
    assertEquals(BATCH, next.head().nextPosition());
    json("transfer", Map.of("before", cut.head(), "after", next.head(), "pending", next.deliveries().size()));
    http = new HttpDelivery(primary, writer, (permit, target) -> {
      assertEquals(writer, permit);
      assertTrue(sinks.stream().anyMatch(s -> s.route.target().binding().equals(target)));
    }, sinks.stream().map(s -> s.route).toList());
  }

  void attach() throws Exception {
    // 固定读方和两项点绑定。换代后授权必须校验新许可，不能继续接受旧写者。
    stream = primary.trackPoints(U, List.of(points), new PointStream.Access() {
      @Override public void requireWrite(Permit owner, PointStream.Binding binding) {
        assertEquals(writer, owner);
        assertTrue(List.of(points).contains(binding));
      }

      @Override public void requireRead(Permit owner, PointStream.Binding binding, Identity subscriber) {
        requireWrite(owner, binding);
        assertEquals(D1.partition().runScope(), subscriber);
      }
    });
    if (!enabled(Profile.SUBSCRIBE)) return;
    readers = new PointSubscription[2];
    for (int n = 0; n < readers.length; n++) {
      // 保管最近原尝试，查证前不提交下一页。独占联验中未知即中止，不在同一会话补写。
      var file = output.resolve("attempt-" + n + ".json");
      readers[n] = new PointSubscription(downstream, D1, route(points[n]), batch -> {
        try {
          Files.writeString(file, WorkerPreparationCodec.write(batch));
        } catch (IOException e) { throw new UncheckedIOException(e); }
      });
      readers[n].start(stream, ZERO);
    }
  }

  void process(List<Reading> rows, BufferedWriter batches) throws Exception {
    long begin = us();
    var steps = new ArrayList<PartitionBatch.Step>();
    var flags = new ArrayList<PartitionBatch.Step>();
    var values = List.of(new ArrayDeque<String>(), new ArrayDeque<String>());
    for (var r : rows) {
      int i = committed + steps.size();
      int key = r.pump() - 1;
      String value = Integer.toString(r.outlet() - r.inlet());
      assertEquals(Integer.toString(expected(i)), value);
      values.get(key).add(value);
      var publication = publish(points[key], i, i, i / RATE, value, "dp-" + i);
      var trigger = new ResultDelivery.Trigger(source, 0, i, id("reading-" + i), points[key].point().assetId());
      var result = new ResultDelivery.Result(SPACE, U.partition().runScope(), id("dp"), trigger, id("out"), 0);
      var digest = PackageDigest.ofBytes(value.getBytes(UTF_8));
      var outputs = sinks.stream().map(s -> new PartitionUpdate.Output(
          new ResultDelivery(result, s.peer.target, digest), bytes(value))).toList();
      steps.add(new PartitionBatch.Step(i, PartitionBatch.Kind.INPUT, trigger, bytes(payload(i)),
          List.of(), publication.points(), List.of(), outputs));
      if (enabled(Profile.MULTI)) {
        var flag = new PartitionBatch.Change(PartitionBatch.Store.STATE, id("high"), trigger.groupId(),
            id("alarm"), bytes(Boolean.toString(r.outlet() >= 280)));
        flags.add(new PartitionBatch.Step(i, PartitionBatch.Kind.INPUT, trigger, bytes(payload(i)),
            List.of(flag), List.of(), List.of(), List.of()));
      }
    }

    var batch = primary.preparePoints(new PartitionBatch(writer, primary.head(), id("dp-" + committed), VERSION, steps));
    primary.checkCapacity(batch);
    assertEquals(Outcome.COMMITTED, primary.submit(batch).outcome());
    long at = us();
    Arrays.fill(saved, committed, committed + BATCH, at);
    committed += BATCH;
    if (committed == BATCH) transfer();
    if (!flags.isEmpty()) {
      submit(high, other, flags.toArray(PartitionBatch.Step[]::new));
      secondary = Math.toIntExact(high.head().nextPosition());
      assertEquals(committed, secondary);
    }
    long second = us();

    if (readers != null) {
      for (int n = 0; n < readers.length; n++) {
        var expected = values.get(n);
        var progress = readers[n].poll(stream, BATCH);
        var page = downstream.committed(downstream.head().commitSeq());
        assertEquals(expected.size(), page.steps().size());
        for (var step : page.steps()) {
          var event = WorkerPreparationCodec.read(PartitionUpdate.decode(step.source()), PointEvent.class);
          assertEquals(points[n].point(), event.point());
          assertEquals(++positions[n], event.position());
          assertEquals(expected.remove(), event.value());
          assertEquals(step.source(), step.downstream().get(0).payload());
        }
        assertEquals(positions[n], progress.confirmed());
      }
      subscribed = Math.toIntExact(downstream.head().nextPosition());
      assertEquals(committed, subscribed);
    }
    long end = us();
    batches.write(committed + "," + begin + "," + at + "," + second + "," + end + "\n");
    batches.flush();
  }

  /** 目标各自拥有一个在途槽。先核验请求、原尝试和目标账本，再计确认。 */
  final class Sink {
    final ReceiptPeer peer;
    final Identity target;
    final HttpDelivery.Route route;
    final BufferedWriter log;
    final BitSet effects = new BitSet();
    volatile int confirmed, puts, queries;
    CompletableFuture<HttpDelivery.Result> call;
    long begin;
    boolean lost;
    final Map<String, String> unknown = new HashMap<>();

    Sink(ReceiptPeer peer, BufferedWriter log) {
      this.peer = peer;
      this.log = log;
      target = peer.target.targetId();
      route = peer.route(LIMIT);
    }

    void advance(boolean launch) throws Exception {
      if (call != null) {
        if (!call.isDone()) return;
        var reply = call.get();
        call = null;
        long time = us();
        assertEquals(1, peer.requests.size());
        var req = peer.requests.get(0);
        peer.requests.clear();
        var progress = reply.status().progress();
        var delivery = progress.delivery();
        int i = Math.toIntExact(delivery.result().trigger().offset());
        assertTrue(i < committed);
        assertEquals(peer.target, delivery.target());
        assertEquals(reply.operation().name(), req.method());
        assertEquals(delivery.effectId().value(), req.effectId());
        assertEquals(reply.attempt().attemptId().value(), req.attemptId());
        var effect = peer.effects.get(req.effectId());
        assertEquals(req.attemptId(), effect.attemptId());
        assertEquals(delivery.payloadDigest().value(), effect.proof().payloadDigest());
        assertEquals(Integer.toString(expected(i)), effect.payload());
        if (reply.operation() == HttpDelivery.Operation.PUT) {
          assertFalse(effects.get(i));
          effects.set(i);
          puts++;
        } else {
          assertEquals(HttpDelivery.Operation.GET, reply.operation());
          assertEquals(unknown.remove(req.effectId()), req.attemptId());
          queries++;
        }
        if (progress.state() == ResultDelivery.State.UNKNOWN) {
          assertEquals(ReceiptPeer.Fault.LOST, req.fault());
          assertNull(unknown.put(req.effectId(), req.attemptId()));
          peer.fault = ReceiptPeer.Fault.NONE;
        } else {
          assertEquals(ResultDelivery.State.ACKNOWLEDGED, progress.state());
          assertEquals(progress.receiptId().value(), effect.proof().receiptId());
          confirmed++;
        }
        log.write(i + "," + pump(i) + "," + effect.payload() + "," + sent[i] + "," + saved[i] + ","
            + begin + "," + time + "," + peer.responseDelayMillis + "," + req.method() + "," + progress.state()
            + "," + req.effectId() + "," + req.attemptId() + "," + effect.proof().receiptId() + "\n");
        if (puts % 20 == 0 || req.fault() != ReceiptPeer.Fault.NONE) log.flush();
      }

      if (!launch || confirmed == committed) return;
      begin = us();
      boolean slow = target.value().equals("B") && phase(begin).equals("slow");
      peer.responseDelayMillis = slow ? DELAY : 0;
      if (slow && !lost) {
        peer.fault = ReceiptPeer.Fault.LOST;
        lost = true;
      }
      call = http.poll(target).toCompletableFuture();
    }

    Object result() {
      var q = http.backlog(target);
      assertEquals(puts, peer.effects.size());
      assertEquals(puts, q.attempts());
      assertEquals(confirmed, q.confirmed());
      assertEquals(unknown.size(), q.unknown());
      assertEquals(0, q.held());
      assertEquals(committed, q.outstanding() + confirmed);
      return Map.of("effects", puts, "confirmed", confirmed, "unknown", q.unknown(), "queries", queries,
          "pending", q.outstanding(), "gap", count - puts);
    }

    String sample() {
      return "," + peer.effects.size() + "," + confirmed + "," + queries;
    }
  }

  String phase(long time) {
    long third = SECONDS.toMicros(seconds / 3);
    if (time >= third * 3) return "cooldown";
    if (profile != Profile.MIXED || time < third) return "normal";
    return time < third * 2 ? "slow" : "recovery";
  }

  int progress(Admin admin, String group, TopicPartition topic) throws Exception {
    if (group == null) return 0;
    try {
      var position = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(10, SECONDS).get(topic);
      return position == null ? 0 : Math.toIntExact(position.offset());
    } catch (ExecutionException e) {
      // 新消费组首次分配前没有位点。已有进度的组消失属于故障。
      if (raw == 0 && e.getCause() instanceof org.apache.kafka.common.errors.GroupIdNotFoundException) return 0;
      throw e;
    }
  }

  void observe(Admin admin, String group, TopicPartition topic, BufferedWriter file) {
    try {
      for (int sec = 0; sec <= seconds + cooldown; sec++) {
        until(start + SECONDS.toNanos(sec));
        var b = sinks.get(1).sample();
        var a = sinks.get(0).sample();
        int done = committed, acceptedCount = accepted.get(), sentCount = issued;
        long time = us();
        raw = progress(admin, group, topic);
        file.write(time + "," + phase(time) + "," + sentCount + "," + acceptedCount + "," + done
            + "," + secondary + "," + subscribed + "," + raw + a + b + "\n");
        file.flush();
      }
    } catch (Throwable problem) {
      failure.compareAndSet(null, problem);
    }
  }

  // 从原交付索引构造只读诊断帧，观测不推进计算头。只取最后一次已提交事件。
  void diagnose(String stage) throws IOException {
    var head = primary.head();
    var steps = primary.committed(head.commitSeq()).steps();
    var last = steps.get(steps.size() - 1);
    var statuses = last.deliveries().stream().map(d -> http.status(d.delivery().effectId()).progress()).toList();
    long now = System.currentTimeMillis();
    var frame = new RunDiagnostics.Frame(writer, head, last.trigger().groupId().value(),
        last.trigger().triggerId().value(), "dp", now, now + 15000, List.of(), null, statuses, true);
    assertEquals(frame, WorkerPreparationCodec.read(WorkerPreparationCodec.write(frame).getBytes(UTF_8),
        RunDiagnostics.Frame.class));
    assertEquals(head, primary.head());
    json("diagnosis-" + stage, frame);
  }

  void work(KafkaConsumer<byte[], byte[]> reader, BufferedWriter batches) throws Exception {
    var rows = new ArrayList<Reading>();
    var phases = new HashSet<String>();
    var pending = new ArrayDeque<Reading>();
    while (System.nanoTime() < cutoff) {
      check();
      for (var sink : sinks) sink.advance(true);
      int a = committed - sinks.get(0).confirmed;
      int b = committed - sinks.get(1).confirmed;
      // 冷却只归还已接管的交付责任。未计算前缀之外的来源积压不得冒充已送达。
      if (Math.max(a, b) > LIMIT - BATCH || committed == count || System.nanoTime() >= deadline) {
        String stage = phase(us());
        if (http != null && phases.add(stage)) diagnose(stage);
        LockSupport.parkNanos(1_000_000);
        continue;
      }
      if (pending.isEmpty()) {
        for (var record : reader.poll(Duration.ofMillis(100))) {
          int i = committed + rows.size() + pending.size();
          assertEquals(i, record.offset());
          assertEquals(payload(i), new String(record.value(), UTF_8));
          pending.add(WorkerPreparationCodec.read(record.value(), Reading.class));
        }
      }
      while (!pending.isEmpty() && rows.size() < BATCH) rows.add(pending.remove());
      if (rows.size() == BATCH) {
        process(rows, batches);
        rows.clear();
      }
    }
    for (var sink : sinks) {
      if (sink.call != null) sink.call.get(30, SECONDS);
      sink.advance(false);
    }
  }

  void run(SchedulerKafka kafka, Admin admin, TopicPartition topic, BufferedWriter curve,
           BufferedWriter batches) throws Exception {
    var config = new HashMap<>(kafka.settings());
    config.put("compression.type", "lz4");
    config.put("enable.idempotence", true);
    config.put("acks", "all");
    var read = new HashMap<>(kafka.settings());
    read.put("enable.auto.commit", false);
    read.put("isolation.level", "read_committed");
    read.put("max.poll.records", BATCH);
    try (var producer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer());
         var reader = new KafkaConsumer<>(read, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      reader.assign(List.of(topic));
      reader.seek(topic, 0);
      producer.partitionsFor(topic.topic());
      source = KafkaPointReader.sourceIdentity(admin, topic.topic());
      var origin = new SourceCatalog.Source(SPACE, source);
      String group = enabled(Profile.BACKUP) ? KafkaRawBackup.groupId(origin) : null;
      var archive = group == null ? null : new KafkaRawBackup(origin, topic.topic(), kafka.settings(),
          URI.create("http://127.0.0.1:" + System.getenv("MIXED_PORT")), System.getenv("MIXED_DATABASE"),
          System.getenv("RAW_TEST_USER"), System.getenv("RAW_TEST_PASSWORD"));
      Thread backup = archive == null ? null : new Thread(archive, "raw-archive");
      if (backup != null) backup.start();

      start = System.nanoTime() + SECONDS.toNanos(1);
      deadline = start + SECONDS.toNanos(seconds);
      cutoff = deadline + SECONDS.toNanos(cooldown);
      var observer = new Thread(() -> observe(admin, group, topic, curve), "sample");
      var sender = new Thread(() -> send(producer, topic), "input");
      try {
        json("start", Map.of("start", Instant.now().plusSeconds(1).toString(), "profile", profile, "seconds", seconds,
            "cooldown", cooldown, "rate", RATE, "source", source.value(), "topic", topic.topic(), "limit", LIMIT,
            "delayMillis", DELAY));
        observer.start();
        sender.start();
        work(reader, batches);
        observer.join();
        sender.join();
        check();
        assertEquals(count, accepted.get());
        assertEquals(count, reader.endOffsets(List.of(topic)).get(topic).longValue());
        assertEquals(committed, primary.head().nextPosition());
        if (archive != null) {
          // 诊断时间只说明本会话最近一次提交。组位置与实际原文仍分别从 Kafka 和 ClickHouse 核实。
          var observation = archive.observe(new BackupObservation.Query("isolated", SPACE.value(), source.value()));
          json("backup-status", observation);
          assertEquals(BackupObservation.State.ENABLED, observation.state());
          assertNotNull(observation.committedAt());
        }
      } finally {
        sender.interrupt();
        observer.interrupt();
        if (backup != null) backup.interrupt();
        sender.join();
        observer.join();
        if (backup != null) {
          backup.join(30000);
          assertFalse(backup.isAlive());
        }
      }
      raw = progress(admin, group, topic);
      json("end", Map.of("accepted", accepted.get(), "lastSendUs", sent[count - 1], "committed", committed,
          "secondary", secondary, "subscribed", subscribed, "raw", raw, "A", sinks.get(0).result(),
          "B", sinks.get(1).result()));
    }
  }

  void execute() throws Exception {
    String columns = "offset,pump,dp,sendUs,commitUs,beginUs,endUs,delayMs,method,state,effect,attempt,receipt";
    try (var broker = new SchedulerKafka(); var a = new ReceiptPeer("A"); var b = new ReceiptPeer("B");
         var first = csv("A", columns); var second = csv("B", columns);
         var curve = csv("curve", "timeUs,phase,issued,accepted,committed,secondary,subscribed,raw,"
             + "effectsA,confirmedA,queriesA,effectsB,confirmedB,queriesB");
         var batches = csv("batches", "next,beginUs,commitUs,secondaryUs,subscribedUs")) {
      broker.start(512 * 1024 * 1024);
      sinks = List.of(new Sink(a, first), new Sink(b, second));
      try (var admin = Admin.create(broker.settings());
           var up = broker.open(broker.newLog(), zero(U), VERSION, U);
           var flags = broker.open(broker.newLog(), zero(other), VERSION, other);
           var sub = broker.open(broker.newLog(), zero(D1), VERSION, D1)) {
        primary = up;
        high = flags;
        downstream = sub;
        attach();
        try {
          run(broker, admin, broker.newLog().log(), curve, batches);
        } finally {
          if (http != null) {
            http.close();
            assertTrue(http.awaitTermination(Duration.ofSeconds(30)));
          }
        }
      }
    }
  }

  public static void main(String[] args) throws Exception { new MixedCapacity(args).execute(); }
}
