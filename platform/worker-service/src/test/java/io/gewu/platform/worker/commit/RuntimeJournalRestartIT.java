package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.WorkerPreparation.Receipt;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.commit.KafkaBatchLog.Binding;
import io.gewu.platform.worker.commit.RuntimeAccess.Attempt;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.errors.InvalidProducerEpochException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 真实 v2 计算日志、独立交付日志和本地归档。控制槽、许可和输入由父测试提供。 */
public class RuntimeJournalRestartIT {
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();
  private static final Identity INPUT = new Identity("input");
  private static final PackageDigest DIGEST = PackageDigest.ofBytes("fixture".getBytes(UTF_8));
  private static final CodecRef FORMAT = new CodecRef(DIGEST, new Manifest.Codec("state",
      "PUBLIC_VALUE_CODEC_V1", WorkerPreparationCodec.class.getName(), "2", new PackagePath("state.json")), DIGEST);
  private static final Boundary START = new Boundary(new Partition(new Identity("plant"), new Identity("run"),
      new Identity("v2"), new Identity("calculate"), new Identity("p0")), 0, 0, DIGEST);
  private static final Receipt RECEIPT = new Receipt("prepare", "worker", "session", "run",
      DIGEST.value(), Receipt.OPERATORS_PREPARED);

  private enum Cut {
    AFTER_SEND(75), AFTER_COMMIT(76);
    final int exit;
    Cut(int exit) { this.exit = exit; }
  }

  private static Authority grant(Boundary head, long epoch, long next) {
    return new Authority(head, epoch, new Identity("owner-" + epoch), Map.of(INPUT, next), FORMAT, null);
  }

  private static byte[] state(long seq) { return ("state-" + seq).getBytes(UTF_8); }

  private static RuntimeCommit frame(Authority owner) {
    long seq = owner.head().commitSeq() + 1;
    long position = owner.nextPositions().get(INPUT);
    var input = new Input(INPUT, position, position + 1, PackageDigest.ofBytes(("row-" + position).getBytes(UTF_8)));
    var action = new Action(new Identity("avg"), new BusinessKey(new Identity("unit"), new Identity("pump")),
        new Identity("publish"), RuntimeWindow.Domain.RUNTIME_CLOCK, 1000 * seq, seq);
    return new RuntimeCommit(2, owner.head(), owner.ownerEpoch(), owner.permitId(), seq, List.of(input),
        FORMAT, PackageDigest.ofBytes(state(seq)), List.of(action), List.of(), List.of());
  }

  private static RuntimeArchive volume(Path root) {
    return new RuntimeArchive(root, WorkerPreparationCodec.MAX_BYTES);
  }

  private static RuntimeCommit original(RuntimeArchive archive, Boundary ref) {
    var bytes = archive.read(ref.frameDigest());
    var frame = CODEC.read(new String(bytes, UTF_8), RuntimeCommit.class);
    assertEquals(ref, CODEC.reference(frame));
    assertArrayEquals(bytes, CODEC.write(frame).getBytes(UTF_8));
    assertArrayEquals(state(ref.commitSeq()), archive.read(frame.stateDigest()));
    return frame;
  }

  /** 测试控制槽只保管最后一次意向。提交结论只能由日志回放或真实事务完成回调给出。 */
  private static class Control implements RuntimeAccess.Control {
    Authority owner;
    Attempt last;
    final RuntimeAccess access;

    Control(Authority grant, Attempt last) {
      this.owner = grant;
      this.last = last;
      access = new RuntimeAccess(RECEIPT, grant, this);
    }

    @Override public void check(Receipt receipt, Authority actual) {
      assertEquals(RECEIPT, receipt);
      assertEquals(owner, actual);
    }

    @Override public Optional<Attempt> latest(Receipt receipt, Authority actual) {
      check(receipt, actual);
      return Optional.ofNullable(last);
    }

    @Override public Optional<Attempt> original(Receipt receipt, Authority actual, Boundary ref) {
      return latest(receipt, actual).filter(attempt -> attempt.candidate().equals(ref));
    }

    @Override public void register(Receipt receipt, Authority actual, RuntimeCommit frame) {
      check(receipt, actual);
      assertTrue(last == null || last.outcome() != Outcome.UNKNOWN);
      frame.requireAppend(actual);
      last = new Attempt(actual.head(), CODEC.reference(frame), Map.of("input", actual.nextPositions().get(INPUT)),
          Map.of("input", frame.inputs().get(0).nextPosition()), Outcome.UNKNOWN);
    }

    @Override public void settle(Receipt receipt, Authority actual, Lookup proof) {
      check(receipt, actual);
      assertEquals(Outcome.UNKNOWN, last.outcome());
      assertEquals(last.candidate(), proof.requested());
      assertNotEquals(Outcome.UNKNOWN, proof.outcome());
      last = new Attempt(last.before(), last.candidate(), last.beforePositions(), last.afterPositions(), proof.outcome());
      if (proof.outcome() == Outcome.COMMITTED)
        owner = grant(last.candidate(), actual.ownerEpoch(), last.afterPositions().get("input"));
    }

    @Override public void checkDelivery(Receipt receipt, Authority actual, long epoch, PackageDigest bindings) {
      check(receipt, actual);
      assertEquals(owner.ownerEpoch(), epoch);
      assertEquals(DIGEST, bindings);
    }
  }

  private static void write(Path path, String value) {
    try {
      Files.writeString(path, value, CREATE_NEW);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  private static Attempt read(Path path) throws IOException {
    return WorkerPreparationCodec.read(Files.readAllBytes(path), Attempt.class);
  }

  /** 仅由 JournalBroker 启动。登记后第一次复核位于 send 已确认与 commitTransaction 之间。 */
  public static void main(String[] args) throws Exception {
    assertEquals(7, args.length);
    assertEquals(Long.parseLong(args[6]), ProcessHandle.current().parent().orElseThrow().pid());
    var binding = new Binding(args[1], Uuid.fromString(args[2]), new TopicPartition(args[3], 0));
    var root = Path.of(args[4]);
    var point = Cut.valueOf(args[5]);
    var prior = read(root.resolve(point + ".prior"));
    var archive = volume(root);
    var before = point == Cut.AFTER_SEND ? grant(prior.candidate(), 1, 1) : grant(prior.before(), 2, 1);
    var candidate = point == Cut.AFTER_SEND ? frame(before) : CODEC.retry(original(archive, prior.candidate()),
        new Lookup(2, prior.candidate(), prior.outcome()), before);
    var ref = CODEC.reference(candidate);
    var control = new Control(before, prior) {
      boolean registered;

      @Override public void register(Receipt receipt, Authority actual, RuntimeCommit batch) {
        super.register(receipt, actual, batch);
        assertEquals(ref, last.candidate());
        write(root.resolve(point + ".intent"), WorkerPreparationCodec.write(last));
        registered = true;
      }

      private void hit() {
        assertTrue(registered);
        assertEquals(Outcome.UNKNOWN, last.outcome());
        write(root.resolve(point + ".hit"), point + " pid=" + ProcessHandle.current().pid()
            + " epoch=" + ref.ownerEpoch() + " seq=" + ref.commitSeq() + " digest=" + ref.frameDigest().value());
        Runtime.getRuntime().halt(point.exit);
      }

      @Override public void check(Receipt receipt, Authority actual) {
        super.check(receipt, actual);
        if (registered && point == Cut.AFTER_SEND) hit();
      }

      @Override public void settle(Receipt receipt, Authority actual, Lookup proof) {
        // appendRuntime 已返回，但控制结算、安装内存头和上层 append 返回均尚未发生。
        super.check(receipt, actual);
        assertEquals(Cut.AFTER_COMMIT, point);
        assertEquals(new Lookup(2, ref, Outcome.COMMITTED), proof);
        hit();
      }
    };
    try (var journal = control.access.open(Map.of("bootstrap.servers", "127.0.0.1:" + args[0]),
        binding, archive, START)) {
      journal.append(candidate, state(2), ignored -> fail());
      fail("EXIT_POINT_MISSED");
    }
  }

  private static void record(String line) {
    System.out.println("restart " + line);
  }

  private static Attempt interrupt(SchedulerKafka kafka, Binding binding, Path root, Cut point,
                                   Attempt prior, RuntimeCommit expected) throws Exception {
    write(root.resolve(point + ".prior"), WorkerPreparationCodec.write(prior));
    int exit = kafka.crashWriter(binding, RuntimeJournalRestartIT.class,
        List.of(root.toString(), point.name(), Long.toString(ProcessHandle.current().pid())));
    assertEquals(point.exit, exit, "子进程未命中预期边界");
    var hit = Files.readString(root.resolve(point + ".hit"));
    var saved = read(root.resolve(point + ".intent"));
    var ref = CODEC.reference(expected);
    assertEquals(new Attempt(expected.predecessor(), ref, Map.of("input", 1L),
        Map.of("input", 2L), Outcome.UNKNOWN), saved);
    assertTrue(hit.matches(point + " pid=[0-9]+ epoch=" + ref.ownerEpoch()
        + " seq=2 digest=" + ref.frameDigest().value()));
    assertEquals(expected, original(volume(root), saved.candidate()));
    record(hit + " exit=" + exit + " intent=" + saved.outcome() + " state=" + expected.stateDigest().value());
    return saved;
  }

  /** 从物理零位读到本次固定末端，逐条比对规范原件。回读不加入消费组、不提交消费位置。 */
  private static long verifyLog(SchedulerKafka kafka, Binding binding, String isolation,
                                RuntimeCommit... expected) {
    var config = new HashMap<>(kafka.settings());
    config.put("isolation.level", isolation);
    config.put("enable.auto.commit", false);
    var log = binding.log();
    var logs = List.of(log);
    try (var reader = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
      reader.assign(logs);
      assertEquals(0L, reader.beginningOffsets(logs).get(log).longValue());
      reader.seek(log, 0);
      long end = reader.endOffsets(logs).get(log);
      var frames = new ArrayList<Boundary>();
      await().pollInSameThread().atMost(30, SECONDS).until(() -> {
        for (var row : reader.poll(Duration.ofMillis(200))) {
          assertTrue(row.offset() < end && frames.size() < expected.length);
          assertArrayEquals(CODEC.write(expected[frames.size()]).getBytes(UTF_8), row.value());
          var ref = CODEC.reference(CODEC.read(new String(row.value(), UTF_8), RuntimeCommit.class));
          frames.add(ref);
          record(isolation + " offset=" + row.offset() + " seq=" + ref.commitSeq()
              + " epoch=" + ref.ownerEpoch() + " digest=" + ref.frameDigest().value());
        }
        return reader.position(log) >= end;
      });
      assertEquals(end, reader.position(log));
      assertEquals(Arrays.stream(expected).map(CODEC::reference).toList(), frames);
      record(isolation + " end=" + end + " frames=" + frames.size());
      return end;
    }
  }

  @Test void resolveOriginalAcrossBothProcessExits(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      var compute = kafka.newLog();
      var delivery = kafka.newLog();
      record("compute=" + compute + " delivery=" + delivery);
      var control = new Control(grant(START, 1, 0), null);
      var first = frame(control.owner);
      RuntimeCheckpoint.Proof proof;
      try (var journal = control.access.open(kafka.settings(), compute, volume(root), START);
           var ledger = DeliveryJournal.open(kafka.settings(), delivery, START, 1,
               control.access.delivery(journal, DIGEST))) {
        var cut = journal.append(first, state(1), ignored -> fail());
        assertEquals(Decision.RESTORE_COMMITTED, ledger.scan(cut.head()));
        proof = RuntimeCheckpoint.capture(cut, journal.committed(cut.head()), state(1), ledger).retain(root);
        record("base seq=" + cut.head().commitSeq() + " input=" + cut.nextPositions().get(INPUT)
            + " checkpoint=" + proof.digest().value());
      }

      // 子进程已登记并收到了 send 确认。先按同代原许可隔离未决事务，不从归档存在推断提交。
      var aborted = frame(control.owner);
      var saved = interrupt(kafka, compute, root, Cut.AFTER_SEND, control.last, aborted);
      var prior = new Control(control.owner, saved);
      Lookup excluded;
      try (var reopened = prior.access.open(kafka.settings(), compute, volume(root), START)) {
        assertEquals(control.owner, reopened.current());
        assertEquals(first, reopened.committed(proof.at()));
        assertEquals(Outcome.NOT_COMMITTED, prior.last.outcome());
        assertEquals(Outcome.UNKNOWN, reopened.lookup(saved.candidate()).outcome());
        excluded = prior.access.delivery(reopened, DIGEST).lookup(saved.candidate());
        assertEquals(new Lookup(2, saved.candidate(), Outcome.NOT_COMMITTED), excluded);
        assertEquals("JOURNAL_COMMIT_MISSING", assertThrows(IllegalStateException.class,
            () -> reopened.reference(2)).getMessage());
        record("resolved=" + excluded.outcome() + " seq=" + reopened.current().head().commitSeq()
            + " input=" + reopened.current().nextPositions().get(INPUT));
      }
      // 两个消费者均读至同一物理末端，不把未稳定事务造成的短前缀误判为中止。
      assertEquals(verifyLog(kafka, compute, "read_uncommitted", first, aborted),
          verifyLog(kafka, compute, "read_committed", first));

      // 仅在原意向得到否定结论后重试，业务材料和批号不变，写权改为第二代。
      var next = grant(proof.at(), 2, 1);
      var retry = CODEC.retry(original(volume(root), saved.candidate()), excluded, next);
      var pending = interrupt(kafka, compute, root, Cut.AFTER_COMMIT, prior.last, retry);
      var resolved = new Control(next, pending);
      var ref = pending.candidate();
      try (var old = resolved.access.open(kafka.settings(), compute, volume(root), START)) {
        assertEquals(Outcome.COMMITTED, resolved.last.outcome());
        assertEquals(grant(ref, 2, 2), old.current());
        assertEquals(ref, old.reference(2));
        assertEquals(retry, old.committed(ref));
        assertEquals(new Lookup(2, ref, Outcome.COMMITTED), old.lookup(ref));
        assertEquals(Outcome.UNKNOWN, old.lookup(saved.candidate()).outcome());
        assertEquals("COMMIT_RETRY_FORBIDDEN", assertThrows(IllegalStateException.class,
            () -> CODEC.retry(retry, old.lookup(ref), old.current())).getMessage());
        var duplicate = assertThrows(IllegalStateException.class, () -> old.append(retry, state(2), ignored -> fail()));
        assertEquals("PREDECESSOR_MISMATCH", duplicate.getMessage());
        assertEquals(grant(ref, 2, 2), old.current());
        record("resolved=" + resolved.last.outcome() + " seq=" + ref.commitSeq()
            + " input=" + old.current().nextPositions().get(INPUT) + " duplicate=" + duplicate.getMessage());

        var winner = new Control(grant(ref, 3, 2), resolved.last);
        try (var journal = winner.access.open(kafka.settings(), compute, volume(root), START)) {
          verifyFencing(old, journal, retry);
          restore(kafka, compute, delivery, root, proof, winner, journal, retry);
        }
      }
      assertEquals(verifyLog(kafka, compute, "read_uncommitted", first, aborted, retry),
          verifyLog(kafka, compute, "read_committed", first, retry));
    }
  }

  private static void verifyFencing(RuntimeJournal old, RuntimeJournal journal, RuntimeCommit retry) {
    var head = journal.current();
    assertEquals("FENCED_WRITER", assertThrows(IllegalStateException.class,
        () -> journal.append(retry, state(2), ignored -> fail())).getMessage());
    // 故意让旧控制替身仍认可旧许可。新实例已取得相同事务身份，旧生产者必须被 broker 拒绝。
    var stale = frame(old.current());
    Throwable cause = assertThrows(RuntimeException.class, () -> old.append(stale, state(3), ignored -> fail()));
    while (cause.getCause() != null) cause = cause.getCause();
    assertTrue(cause instanceof ProducerFencedException || cause instanceof InvalidProducerEpochException,
        cause.getClass().getSimpleName());
    assertEquals("JOURNAL_REOPEN_REQUIRED", assertThrows(IllegalStateException.class, old::current).getMessage());
    assertEquals(head, journal.current());
    record("epoch=" + head.ownerEpoch() + " staleFrame=FENCED_WRITER broker=" + cause.getClass().getSimpleName());
  }

  private static void restore(SchedulerKafka kafka, Binding compute, Binding delivery, Path root,
                              RuntimeCheckpoint.Proof proof, Control winner, RuntimeJournal journal,
                              RuntimeCommit retry) throws IOException {
    var base = RuntimeCheckpoint.load(root, proof);
    var archive = volume(root);
    try (var ledger = DeliveryJournal.open(kafka.settings(), delivery, START, 3,
        winner.access.delivery(journal, DIGEST), base.delivery())) {
      var ref = CODEC.reference(retry);
      assertEquals(Decision.RESTORE_COMMITTED, ledger.scan(ref));
      var access = new RuntimeRecovery.Access() {
        @Override public Authority current() { return journal.current(); }
        @Override public Lookup lookup(Boundary candidate) { return journal.lookup(candidate); }
        @Override public byte[] state(Boundary committed) {
          return archive.read(journal.committed(committed).stateDigest());
        }
      };
      var cut = RuntimeRecovery.restore(kafka.settings(), compute, proof, base, ledger, access).checkpoint();
      assertEquals(ref, cut.at());
      assertEquals(Map.of(INPUT, 2L), cut.nextPositions());
      assertArrayEquals(state(2), cut.stateBytes());
      assertEquals(retry.pendingActions(), cut.pendingActions());
      assertEquals(ref, cut.delivery().scanned());
      assertEquals(ref, cut.delivery().releaseThrough());
      record("recovered seq=" + cut.at().commitSeq() + " input=" + cut.nextPositions().get(INPUT)
          + " timerGeneration=" + cut.pendingActions().get(0).generation()
          + " state=" + PackageDigest.ofBytes(cut.stateBytes()).value() + " checkpoint=" + cut.proof().digest().value());
    }
  }
}
