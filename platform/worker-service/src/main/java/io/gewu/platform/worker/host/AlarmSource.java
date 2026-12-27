package io.gewu.platform.worker.host;

import static io.gewu.platform.worker.host.EventStateCodec.bytes;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import io.gewu.platform.worker.ingress.AlarmIngress.Taken;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import io.gewu.platform.worker.ingress.BranchTimeline.Action;
import java.util.*;

/** 单机组运行私有的来源候选。提交失败即废弃，重启只用已确认输入复原每泵原报与未决队列。 */
final class AlarmSource {
  private final AssetBindingSnapshot assets;
  private final EventPackages packages;
  private final EventPartition source;
  private final BusinessKey group;
  private final NavigableMap<RuntimeWindow.Order, Pending> pending = new TreeMap<>();
  private final Map<Identity, Reading> latest = new HashMap<>();
  private long revision;
  private long late;
  private long size;

  AlarmSource(AssetBindingSnapshot assets, EventPackages packages, EventPartition source, BusinessKey group) {
    this.assets = assets;
    this.packages = packages;
    this.source = source;
    this.group = group;
  }

  private Reading reading(Frame frame) {
    var report = frame.reading().report();
    var position = report.position();
    var rows = new DataStreamJsonCodec().parse(assets.stream(), position.partition(), position.position(),
        new String(PartitionUpdate.decode(frame.source()), UTF_8));
    var matches = rows.stream().map(assets::resolve).flatMap(Optional::stream).toList();
    if (matches.size() != 1 || !matches.get(0).reading().deviceId().equals(report.deviceId()))
      throw new IllegalArgumentException("ALARM_POINT_MISMATCH");
    return matches.get(0).reading();
  }

  void take(Taken taken, boolean replay) {
    var frame = taken.frame();
    var output = new ArrayList<AlarmBatch.Output>();
    Calculation cause;
    if (frame.action() == Action.DATA) {
      reading(frame);
      var sample = RuntimeIdentities.sampling(frame.sample(), group.domain(), List.of());
      cause = new Calculation(group, sample.sampleGroupId(), null, List.of());
      if (frame.late() || frame.violatesProgress()) late++;
      else {
        var item = new Pending(frame, bytes(frame).length);
        pending.put(frame.reading().order(), item);
        size = Math.addExact(size, item.bytes());
      }
    } else {
      cause = new Calculation(group, null, AlarmBatch.trigger(frame), List.of());
      // 严格进度只封闭左侧。相同采样时刻保持原接管顺序，每次替换一个泵，过期或缺员由快照明确中断。
      while (frame.marker() != null && !pending.isEmpty() && pending.firstKey().timeMillis() < frame.closedThrough()) {
        var item = pending.pollFirstEntry().getValue();
        var input = item.frame();
        var row = reading(input);
        latest.put(row.deviceId(), row);
        size -= item.bytes();
        revision++;
        if (replay) continue;
        var event = GroupTemperatureSnapshot.capture(assets, latest.values(), row.timestampMillis(),
            input.reading().validForMillis(), revision);
        var sample = RuntimeIdentities.sampling(input.sample(), group.domain(), List.of());
        output.add(new AlarmBatch.Output(sample.sampleGroupId(), sample.triggerId(), packages.connect(event)));
      }
    }

    if (replay && frame.takeoverSeq() < source.size()) return;
    var branch = new BranchState(frame.takeoverSeq(), frame.closedThrough(), null, pending, Map.of(), null);
    var state = new Snapshot(source.part, Map.of(frame.branchId(), branch), pending.size(), size, 0, null);
    if (replay) {
      if (!source.state.equals(state) || source.late != late || source.outputs().size() != revision)
        throw new IllegalStateException("EVENT_STATE_CONFLICT");
    } else {
      source.alarm(bytes(taken), state, late, frame.recordedAtMillis(), cause, output);
    }
  }
}
