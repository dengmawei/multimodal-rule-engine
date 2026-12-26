package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.worker.ingress.PointRouter;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** 单条实时均温计划。先让全部设备各报一次，计量期内每报都必须对两个目标各产生一个效果。 */
final class TemperatureLoad {
  static final int DEVICES = 10_000, MEMBERS = 100;
  static final Identity SPACE = new Identity("plant-a"), NODE = new Identity("mean");
  static final Identity VERSION = new Identity("temperature-v1");
  static final int RATE = 5000;
  private final Map<Identity, AssetBindingSnapshot> snapshots = new LinkedHashMap<>();
  private final ReadScope scope;
  private final PointRouter router;
  private final boolean hot;
  private final int[] last = new int[DEVICES];
  private final int[] sums = new int[DEVICES / MEMBERS];

  TemperatureLoad(boolean hot) throws Exception {
    this.hot = hot;
    var codec = new AssetBindingSnapshotJsonCodec();
    var ref = new SnapshotRef(SPACE, new Identity("G1"), new Revision("1"),
        new PackageDigest("sha256:e3bf197b23fc418f84d507d741ec1c60ae957ae70afda7ff033c8a53e49d5c9d"));
    var base = codec.read(Files.readString(Path.of(System.getProperty("load.snapshot"))),
        ref, new ReadScope(SPACE, Set.of(ref.groupId())));
    var selections = new ArrayList<PointRouter.Selection>();
    for (int i = 0; i < DEVICES; i += MEMBERS) {
      var bindings = new LinkedHashMap<Identity, Binding>();
      for (int d = i; d < i + MEMBERS; d++)
        bindings.put(new Identity("P" + d), new Binding(new Identity("cp" + d), new Identity("D" + d),
            "properties.de", new Identity("bp" + d), new Revision("1")));
      var group = group(i);
      var snapshot = codec.freeze(group, new Revision("1"), base.stream(), base.template(),
          List.copyOf(bindings.keySet()), bindings);
      snapshots.put(group, snapshot);
      selections.add(new PointRouter.Selection(codec.write(snapshot), snapshot.ref(), 15000));
    }
    scope = new ReadScope(SPACE, snapshots.keySet());
    router = new PointRouter(selections, scope);
  }

  PackageDigest digest() { return router.planDigest(); }

  private static Identity group(int device) { return new Identity("G" + device / MEMBERS); }

  private int device(int offset) {
    if (offset < DEVICES) return offset;
    int i = (offset - DEVICES) % DEVICES;
    int groups = DEVICES / MEMBERS;
    return hot ? i % MEMBERS : (i % groups) * MEMBERS + i / groups;
  }

  private static int temperature(int offset) { return 20 + offset % 37; }

  String payload(int offset) {
    return "{\"deviceId\":\"D" + device(offset) + "\",\"timestamp\":" + (1767225600000L + offset / 5)
        + ",\"properties\":{\"de\":" + temperature(offset) + ",\"nde\":41}}";
  }

  /** 仅在日志确认后取样。读出原批最后一个事件，重建成员时刻并编码诊断帧。 */
  void diagnose(PartitionJournal journal, Permit owner, PointGroup.Result result) {
    var head = journal.head();
    var batch = journal.committed(head.commitSeq());
    assertEquals(head, batch.reference().result());
    var step = batch.steps().get(batch.steps().size() - 1);
    var members = result.members().stream().map(m -> new RunDiagnostics.Member(m.assetId().value(),
        RunDiagnostics.State.VALID, Instant.ofEpochMilli(m.reading().timestampMillis()).toString(), null)).toList();
    long now = System.currentTimeMillis();
    var frame = new RunDiagnostics.Frame(owner, head, step.trigger().groupId().value(),
        step.trigger().triggerId().value(), NODE.value(), now, now + 15000, members, null, List.of(), true);
    var copy = WorkerPreparationCodec.read(WorkerPreparationCodec.write(frame).getBytes(UTF_8), RunDiagnostics.Frame.class);
    assertEquals(frame, copy);
    assertEquals(MEMBERS, copy.members().size());
    assertEquals(payload((int) step.position()), new String(PartitionUpdate.decode(step.source()), UTF_8));
    assertEquals(head, journal.head());
  }

  /** 用同一快照独立回放一组预热报文。只调用解析与均温，不借用运行态和交付客户端。 */
  void replay(int offset) {
    int first = device(offset) / MEMBERS * MEMBERS;
    var snapshot = snapshots.get(group(first));
    var trial = new PointGroup(snapshot, 15000);
    var parser = new DataStreamJsonCodec();
    int sum = 0;
    for (int i = 0; i < MEMBERS; i++) {
      sum += temperature(first + i);
      var result = trial.evaluate(parser.parse(snapshot.stream(), 0, i, payload(first + i)));
      if (i + 1 == MEMBERS) assertEquals(sum / (double) MEMBERS, result.mean().orElseThrow());
      else assertTrue(result.mean().isEmpty());
    }
  }

  record Computed(PartitionBatch.Step step, PointGroup.Result group, double expected) {}

  Computed compute(int offset, String body, Identity run, List<Target> targets) {
    assertEquals(payload(offset), body);
    int d = device(offset);
    var key = group(d);
    var routed = router.accept(scope, 0, offset, body);
    assertFalse(routed.duplicate());
    assertEquals(1, routed.groups().size());
    var group = routed.groups().get(0);
    assertEquals(key, group.reading().snapshotRef().groupId());
    assertEquals("P" + d, group.reading().assetId().value());

    // 独立整数台账核对每一笔均值，不能从已产生的输出反推应发量。
    sums[d / MEMBERS] += temperature(offset) - last[d];
    last[d] = temperature(offset);
    double expected = sums[d / MEMBERS] / (double) MEMBERS;
    boolean complete = offset >= DEVICES || offset % MEMBERS == MEMBERS - 1;
    assertEquals(complete, group.mean().isPresent());
    if (complete) assertEquals(expected, group.mean().orElseThrow());

    var logical = new Partition(SPACE, run, VERSION, NODE, key);
    var update = PointUpdate.freeze(logical, offset, body.getBytes(UTF_8), group, targets);
    assertEquals(complete ? targets.size() : 0, update.outputs().size());
    var change = new PartitionBatch.Change(PartitionBatch.Store.STATE, NODE, key,
        group.reading().assetId(), update.delta());
    var step = new PartitionBatch.Step(offset, PartitionBatch.Kind.INPUT, update.input().trigger(), update.source(),
        List.of(change), List.of(), List.of(), update.outputs());
    return new Computed(step, group, expected);
  }
}
