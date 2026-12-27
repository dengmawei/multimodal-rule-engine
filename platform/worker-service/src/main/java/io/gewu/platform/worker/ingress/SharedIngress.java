package io.gewu.platform.worker.ingress;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.SamplingEvent.Report;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.IngressBranch;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.worker.commit.PartitionBatch;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 只合并同一授权域、用途、完整解析声明与物理读区间。各运行自行保管尝试、提交或放弃本轮。 */
public final class SharedIngress {
  private SharedIngress() {}

  /** grant 是受信宿主冻结的有效读权限摘要，含主体、凭据绑定及可读范围，不能用客户端传值替代鉴权。 */
  public record Key(DataStreamContract stream, PackageDigest grant, Identity purpose) {
    public Key { List.of(stream, grant, purpose); }
  }

  /** 一个运行入口拥有一个独占日志。设备可扇出到多个业务键，目标阶段内由冻结分区函数决定归属。 */
  public record Subscription(Key key, Partition ingress, Map<Integer, Long> starts,
                             Identity stage, Map<Identity, List<Identity>> subjects, List<IngressBranch> branches) {
    public Subscription(Key key, Partition ingress, Map<Integer, Long> starts,
                        Identity stage, Map<Identity, List<Identity>> subjects) {
      this(key, ingress, starts, stage, subjects, List.of());
    }

    public static Subscription timed(Key key, Partition ingress, Map<Integer, Long> starts,
                                     Identity stage, List<IngressBranch> branches) {
      return new Subscription(key, ingress, starts, stage, bindings(branches), branches);
    }

    private static Map<Identity, List<Identity>> bindings(List<IngressBranch> branches) {
      var devices = new HashMap<Identity, Set<Identity>>();
      for (var branch : branches)
        for (var input : branch.inputs())
          devices.computeIfAbsent(input.lane().device(), ignored -> new LinkedHashSet<>()).add(branch.subject());
      var result = new HashMap<Identity, List<Identity>>();
      devices.forEach((device, keys) -> result.put(device, List.copyOf(keys)));
      return result;
    }

    public Subscription {
      starts = Map.copyOf(starts);
      branches = List.copyOf(branches);
      if (!branches.isEmpty()) {
        if (!bindings(branches).equals(subjects)
            || branches.stream().map(IngressBranch::branchId).distinct().count() != branches.size())
          throw new IllegalArgumentException("INGRESS_BRANCH_CONFLICT");
        for (var branch : branches) branch.requireSource(key.stream(), starts.keySet());
      }
      if (!key.stream().ref().spaceId().equals(ingress.spaceId()) || ingress.stageId().equals(stage)
          || starts.isEmpty() || starts.entrySet().stream().anyMatch(e -> e.getKey() < 0 || e.getValue() < 0)
          || subjects.isEmpty()) throw new IllegalArgumentException("INGRESS_BINDING_INVALID");

      var frozen = new HashMap<Identity, List<Identity>>();
      subjects.forEach((device, keys) -> {
        if (keys.isEmpty() || Set.copyOf(keys).size() != keys.size())
          throw new IllegalArgumentException("INGRESS_SUBJECT_INVALID");
        frozen.put(device, List.copyOf(keys));
      });
      subjects = Map.copyOf(frozen);
      Objects.requireNonNull(stage);
    }

    /** 起点同时约束历史回放时的订阅语义，授权或绑定变化须重新准入。 */
    public Boundary start() {
      var positions = new TreeMap<String, Long>();
      starts.forEach((p, offset) -> positions.put(p.toString(), offset));
      var base = List.of(key.stream(), key.grant(), key.purpose(), positions, stage, subjects);
      var digest = branches.isEmpty() ? PlanningFingerprint.of("shared-ingress-v1", base)
          : PlanningFingerprint.of("shared-ingress-v2", List.of(base, WorkerPreparationCodec.write(branches)));
      return new Boundary(ingress, 0, 0, digest);
    }

    public Identity version() { return branches.isEmpty() ? IngressRun.VERSION : IngressRun.TIMED_VERSION; }
  }

  public record Cursor(Key key, int partition, long from) {}

  /** 单个运行先取得自己的读请求，撤权或暂停只影响该运行。 */
  public static final class Request {
    private final IngressRun run;
    private final Cursor cursor;

    Request(IngressRun run, Cursor cursor) {
      this.run = run;
      this.cursor = cursor;
    }

    public Cursor cursor() { return cursor; }
    public Partition ingress() { return run.ingress(); }

    void check() { run.requireAccess(); }

    /** 由各运行的提交线程独立调用。相同来源的旧回调不能移交给接管后的新会话。 */
    public boolean commit(Read read, Consumer<PartitionBatch> retain) {
      if (!cursor.key().equals(read.cursor.key()) || cursor.partition() != read.cursor.partition())
        throw new IllegalArgumentException("INGRESS_READ_MISMATCH");
      if (!cursor.equals(read.cursor) && read.offset() >= cursor.from())
        throw new IllegalStateException("INGRESS_GAP");
      return run.commit(read, retain);
    }
  }

  public static Map<Cursor, List<Request>> group(Collection<Request> requests) {
    return requests.stream().collect(Collectors.groupingBy(Request::cursor, LinkedHashMap::new,
        Collectors.toUnmodifiableList()));
  }

  /** 读取线程只分配不可变交接项。按入口交给各自的有界提交队列，满载可放弃本次领取。 */
  public record Handoff(Request request, Read read) {
    public Handoff {
      if (!request.cursor().equals(read.cursor)) throw new IllegalArgumentException("INGRESS_READ_MISMATCH");
    }

    public boolean commit(Consumer<PartitionBatch> retain) { return request.commit(read, retain); }
  }

  /** 仅来源适配器可构造。一笔可见记录前可能存在事务标记，from 必须是实际 seek 的起点。 */
  public static final class Read {
    final Cursor cursor;
    final Report report;
    final String source;
    final Long firstReceivedAtMillis;

    Read(Cursor cursor, long offset, String raw) {
      this(cursor, offset, raw, null);
    }

    Read(Cursor cursor, long offset, String raw, Long firstReceivedAtMillis) {
      if (offset < cursor.from() || offset == Long.MAX_VALUE)
        throw new IllegalArgumentException("INGRESS_OFFSET_INVALID");

      this.cursor = cursor;
      this.firstReceivedAtMillis = firstReceivedAtMillis;
      var rows = new DataStreamJsonCodec().parse(cursor.key().stream(), cursor.partition(), offset, raw);
      var first = rows.get(0);
      var points = rows.stream().map(row -> row.field().pointCode()).collect(Collectors.toSet());
      var bytes = raw.getBytes(UTF_8);
      report = new Report(first.source(), first.deviceId(), first.timestampMillis(), points,
          PackageDigest.ofBytes(bytes));
      source = PartitionUpdate.encode(bytes);
    }

    public long offset() { return report.position().position(); }
    public Long firstReceivedAtMillis() { return firstReceivedAtMillis; }
  }
}
