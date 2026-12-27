package io.gewu.platform.worker.host;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.RuntimeJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import java.util.*;
import java.util.function.Function;

/** 一次已证进度与该原批的全部输出不可拆分。即使本批没有事件，后级也须复核上游原批。 */
record AlarmBatch(Boundary upstream, Frame marker, List<Item> items) {
  record Item(Transfer transfer, EventRecord event) {}
  record Output(Identity sample, Identity trigger, EventRecord event) {}
  private static final RuntimeJsonCodec CODEC = new RuntimeJsonCodec();

  byte[] identity() {
    return EventStateCodec.bytes(List.of(upstream, marker, items.stream().map(Item::transfer).toList()));
  }

  static AlarmBatch read(AlarmChannel.Reserve request, Partition receiver, Frame marker,
                         RuntimeCommit frame, Lookup proof, Function<PackageDigest, byte[]> read) {
    var ref = CODEC.reference(frame);
    var origin = ref.partition();
    var group = new BusinessKey(new Identity("groups"), request.ref().groupId());
    int index = AlarmPlan.IDS.indexOf(receiver.stageId().value());
    if (index < 1 || !ref.equals(proof.requested()) || proof.outcome() != Outcome.COMMITTED
        || !origin.spaceId().equals(request.ref().spaceId()) || !origin.version().equals(request.version())
        || !origin.runScope().value().equals(request.command().runScope())
        || !origin.stageId().value().equals(AlarmPlan.IDS.get(index - 1))
        || !origin.partitionId().value().equals("p0")
        || !receiver.equals(new Partition(origin.spaceId(), origin.runScope(), origin.version(),
            receiver.stageId(), origin.partitionId()))
        || !marker.subject().equals(group.value()) || marker.marker() == null
        || frame.calculations().isEmpty()
        || !frame.calculations().get(0).key().equals(group)
        || !trigger(marker).equals(frame.calculations().get(0).triggerId())
        || frame.handoffs().size() != frame.calculations().stream().mapToInt(c -> c.results().size()).sum())
      throw new SecurityException("ALARM_TRANSFER_MISMATCH");

    var items = new ArrayList<Item>();
    for (int i = 0; i < frame.handoffs().size(); i++) {
      var transfer = CODEC.transfer(frame, proof, i);
      var route = transfer.route();
      var raw = read.apply(route.payloadDigest());
      if (!route.destinationStage().equals(receiver.stageId()) || !route.destinationPartition().equals(receiver.partitionId())
          || !transfer.originalKey().equals(group) || !route.destinationKey().equals(group)
          || !PackageDigest.ofBytes(raw).equals(route.payloadDigest()))
        throw new SecurityException("ALARM_TRANSFER_MISMATCH");
      var event = EventPartition.EVENTS.decode(new String(raw, UTF_8));
      if (!event.trace().isEmpty() || !Arrays.equals(raw, EventPartition.EVENTS.encode(event).getBytes(UTF_8))
          || !new PublicValue.TextValue(group.value().value()).equals(event.entityKey()))
        throw new SecurityException("ALARM_OUTPUT_MISMATCH");

      // 唯有固定 mapping.in 可在校验告警来源、原结果键和交接原字节之后重建来源字段。
      if (index == 3) event = AlarmChannel.mapping(request, receiver, frame, proof, i, raw);
      items.add(new Item(transfer, event));
    }
    return new AlarmBatch(ref, marker, List.copyOf(items));
  }

  static Identity trigger(Frame marker) {
    return new Identity(EventStateCodec.digest(List.of("alarm-progress-v1", marker)).value());
  }
}
