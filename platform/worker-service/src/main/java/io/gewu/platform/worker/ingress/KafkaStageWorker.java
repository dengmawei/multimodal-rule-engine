package io.gewu.platform.worker.ingress;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.worker.ingress.PointHandoff.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.consumer.ConsumerConfig;

/** 单消费线程驱动的多阶段 Worker。宿主持有授权和限速令牌，负责在结果接管后按原身份确认。 */
public final class KafkaStageWorker implements AutoCloseable {
  public record Run(Identity id, Path directory, Map<Integer, Long> starts, int maxRecordBytes) {
    public Run {
      starts = Map.copyOf(starts);
      if (maxRecordBytes <= 0) throw new IllegalArgumentException("INVALID_RECORD_LIMIT");
    }
  }

  public enum Stop { NONE, MERGE_HEAD, HANDOFF_FULL, MEAN_THROTTLED, OUTPUT_UNCONFIRMED }

  /** next 是来源下一位置。各组阶段位置从零起算，分别表示已处理的采样数和完整集合数。 */
  public record Status(Stage stage, BatchId pending, Map<Integer, Long> next, Map<Integer, Long> ends,
                       Map<String, Long> associate, Map<String, Long> mean, int buffered,
                       int queued, Stop stop, long waitNanos, PointRouter.Step output) {}

  private final PointRouter router;
  private final PointCheckpoint checkpoint;
  private final KafkaPointReader reader;
  private final int maxBytes;
  private Progress progress;
  private boolean closed;
  private long waitingSince;
  private long waited;
  private boolean blocked;

  /** 新建必须使用空运行目录，恢复必须提供原目录、计划、起点与运行身份。 */
  public KafkaStageWorker(Map<String, Object> settings, String topic, List<PointRouter.Selection> plan,
      ReadScope scope, Run run, boolean resume) throws IOException {
    router = new PointRouter(plan, scope);
    maxBytes = run.maxRecordBytes();
    var config = new HashMap<>(settings);
    config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
    config.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, maxBytes);
    config.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, maxBytes);

    checkpoint = new PointCheckpoint(run.directory());
    try {
      progress = checkpoint.open(Progress.initial(run.id(), router.planDigest(), run.starts()), resume);
      reader = new KafkaPointReader(config, topic, progress.next(), router);
      try {
        reader.resumeRound(progress.next(), progress.ends());
      } catch (RuntimeException failure) {
        reader.close();
        throw failure;
      }
    } catch (IOException | RuntimeException failure) {
      checkpoint.close();
      throw failure;
    }
  }

  /** 每次至多完成一次交接。令牌不足时原槽不动，不 poll，也不让同组后继越过。 */
  public Status advance(ReadScope scope, Duration timeout, boolean meanReady) throws IOException {
    requireAccess(scope);
    try {
      long now = System.nanoTime();
      boolean throttled = progress.stage() == Stage.MEAN && !meanReady;
      if (blocked) waited += now - waitingSince;
      waitingSince = now;
      blocked = throttled;
      if (throttled || progress.stage() == Stage.OUTPUT) return status(scope);

      var candidate = switch (progress.stage()) {
        case INPUT -> progress.receive(router, reader.fetch(timeout, 1, maxBytes), reader.roundFinished());
        case ASSOCIATE -> progress.associate(router);
        case MEAN -> progress.calculate(router);
        case OUTPUT -> throw new IllegalStateException("OUTPUT_UNCONFIRMED");
      };
      if (candidate != progress) install(candidate);
      return status(scope);
    } catch (IOException | RuntimeException failure) {
      stop(failure);
      throw failure;
    }
  }

  /** 输出责任在确认前可重复读取。下游按 BatchId 幂等接管，失联时保留原槽并查证。 */
  public void acknowledge(ReadScope scope, BatchId id) throws IOException {
    requireAccess(scope);
    var candidate = progress.acknowledge(id);
    try {
      install(candidate);
    } catch (IOException | RuntimeException failure) {
      stop(failure);
      throw failure;
    }
  }

  private void install(Progress candidate) throws IOException {
    checkpoint.save(candidate);
    progress = candidate;
  }

  public Status status(ReadScope scope) {
    requireAccess(scope);
    var sequences = new TreeMap<String, Long>();
    progress.groups().forEach((group, state) -> sequences.put(group, state.sequence()));
    var reason = switch (progress.stage()) {
      case INPUT -> reader.needsHead() ? Stop.MERGE_HEAD : Stop.NONE;
      case ASSOCIATE -> Stop.HANDOFF_FULL;
      case MEAN -> blocked ? Stop.MEAN_THROTTLED : Stop.HANDOFF_FULL;
      case OUTPUT -> Stop.OUTPUT_UNCONFIRMED;
    };
    var batch = progress.pending();
    return new Status(progress.stage(), batch == null ? null : batch.id(), progress.next(),
        progress.ends(), Map.copyOf(sequences), progress.means(), reader.buffered(),
        batch == null ? 0 : 1, reason, waited + (blocked ? System.nanoTime() - waitingSince : 0),
        progress.stage() == Stage.OUTPUT ? progress.output(router) : null);
  }

  private void requireAccess(ReadScope scope) {
    if (closed) throw new IllegalStateException("WORKER_CLOSED");
    router.requireAccess(scope);
  }

  private void stop(Exception failure) {
    try { close(); }
    catch (IOException | RuntimeException release) { failure.addSuppressed(release); }
  }

  @Override public void close() throws IOException {
    if (closed) return;
    closed = true;
    try { reader.close(); }
    finally { checkpoint.close(); }
  }
}
