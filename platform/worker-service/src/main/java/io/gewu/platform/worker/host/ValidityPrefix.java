package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.SamplingValidity.Profile;
import io.gewu.platform.worker.commit.PartitionBatch;
import io.gewu.platform.worker.ingress.BranchTimeline;
import java.util.*;

/** 只接受正式及时单源单分区图。逐帧将入口原报、已提交关系帧和实际交接集合配对。 */
record ValidityPrefix(Profile profile, SamplingPump.Inlet inlet, RuntimeSamplingStage.Binding join, int partition) {
  record Cut(long sequence, String ingress, String stage, long nextOffset) {}

  Cut current(long next) {
    var origin = inlet.journal().recoveryHead(inlet.permit());
    var computed = join.journal().current().head();
    if (origin.commitSeq() != computed.commitSeq() || next != inlet.ingress().next().get(partition))
      throw new IllegalStateException("VALIDITY_UNSETTLED");
    return new Cut(origin.commitSeq(), origin.frameDigest().value(), computed.frameDigest().value(), next);
  }

  MemberValidity.Contribution original(Cut cut) {
    var n = cut.sequence();
    var ingress = inlet.journal();
    require(ingress.recoveryHead(inlet.permit()).commitSeq() >= n);
    var batch = ingress.committed(n);
    require(batch.reference().result().frameDigest().value().equals(cut.ingress()) && batch.steps().size() == 1);
    var step = batch.steps().get(0);
    require(step.kind() == PartitionBatch.Kind.INPUT && step.downstream().size() == 1);
    var frame = BranchTimeline.Frame.decode(step.downstream().get(0).payload());
    var reading = frame.reading();
    var report = reading.report();
    var position = report.position();
    require(reading.timeSource() == RuntimeWindow.TimeSource.SAMPLE && reading.validForMillis() == profile.age()
        && reading.takeoverSeq() == n && frame.takeoverSeq() == n && reading.branchId().equals(frame.subject())
        && profile.members().contains(frame.subject().value()) && position.partition() == partition
        && position.stream().sourceInstanceId().value().equals(profile.source())
        && position.position() == step.trigger().offset() && position.position() + 1 == cut.nextOffset()
        && report.payloadDigest().equals(PackageDigest.ofBytes(PartitionUpdate.decode(frame.source()))));

    var ref = join.journal().reference(n);
    var committed = join.journal().committed(ref);
    require(ref.frameDigest().value().equals(cut.stage()) && committed.inputs().size() == 1
        && committed.inputs().get(0).position() == n - 1);
    // 关系算子忽略迟到整报时没有贡献，不能从入口自行创造一份。
    if (committed.handoffs().isEmpty()) return null;
    require(committed.handoffs().size() == 1);
    var transfer = committed.handoffs().get(0);
    var bytes = join.archive().read(transfer.payloadDigest());
    var message = WorkerPreparationCodec.read(bytes, SamplingTopology.Message.class);
    var sample = new SamplingEventJsonCodec().readEvent(message.sampling());
    require(message.stage().value().equals(profile.stage()) && sample.reports().equals(List.of(report))
        && message.original().groupId().value().equals(profile.group())
        && message.original().sourceInstance().equals(position.stream().sourceInstanceId())
        && message.original().sourcePartition() == partition && message.original().offset() == position.position()
        && message.rows().size() == 1 && message.rows().get(0).port().portId().value().equals("members"));
    var event = new EventRecordJsonCodec().decode(message.rows().get(0).event());
    var data = event.payload().values();
    require(new Int32Value(profile.members().size()).equals(data.get("expectedCount"))
        && new Int32Value(Math.toIntExact(profile.age())).equals(data.get("ageMs"))
        && new TextValue(profile.relation()).equals(data.get("snapshot")));
    var seen = new HashSet<String>();
    MemberValidity.Contribution result = null;
    for (var item : ((ListValue) data.get("temp")).values()) {
      var row = ((ObjectValue) item).values();
      var member = ((TextValue) row.get("member")).value();
      require(seen.add(member));
      if (member.equals(frame.subject().value())) {
        require(SamplingTopology.time(report.timestampMillis()).equals(row.get("at")));
        result = new MemberValidity.Contribution(member, report.timestampMillis(), position.position(),
            report.payloadDigest().value(), cut.stage(), row.get("value") instanceof Float64Value);
      }
    }
    require(seen.equals(profile.members()) && result != null
        && join.journal().lookup(ref).outcome() == RuntimeCommit.Outcome.COMMITTED);
    return result;
  }

  private static void require(boolean ok) {
    if (!ok) throw new IllegalStateException("VALIDITY_ORIGINAL_MISMATCH");
  }
}
