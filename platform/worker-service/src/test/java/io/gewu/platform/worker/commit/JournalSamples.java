package io.gewu.platform.worker.commit;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.ResultDelivery;
import io.gewu.platform.plan.ResultDelivery.*;
import io.gewu.platform.worker.commit.PartitionBatch.*;
import java.util.List;

/** G1 单分区样本。原位置 700 起，阶段位置 20 起，温度与输出由样本预置。 */
final class JournalSamples {
  static final Partition G1 = new Partition(id("plant"), id("run"), id("v3"), id("average"), id("p0"));
  static final Boundary START = new Boundary(G1, 0, 20, PackageDigest.ofBytes("start".getBytes(UTF_8)));
  static final Identity VERSION = id("members-v1");

  static Identity id(String value) { return new Identity(value); }

  static Permit permit(long epoch) { return new Permit(G1, epoch, id("grant-" + epoch)); }

  static String bytes(String value) { return PartitionUpdate.encode(value.getBytes(UTF_8)); }

  static PartitionBatch batch(long epoch, Boundary head, String name, Step... steps) {
    return new PartitionBatch(permit(epoch), head, id(name), VERSION, List.of(steps));
  }

  static Step input(long position, String temperature, String mean) {
    var device = id(position == 21 ? "P102" : "P101");
    var trigger = new Trigger(id("pumps"), 0, 680 + position, device, id("G1"));
    var change = new Change(Store.STATE, id("avg"), id("G1"), device, bytes(temperature));
    var source = bytes(device.value() + "=" + temperature);
    if (mean == null) {
      return new Step(position, Kind.INPUT, trigger, source, List.of(change), List.of(), List.of(), List.of());
    }

    var result = new Result(G1.spaceId(), G1.runScope(), id("avg"), trigger, id("out"), 0);
    var points = List.of(new PointUpdate(id("mean"), id("binding-1"), bytes(mean)));
    var downstream = List.of(new StageInput(id("next"), id("p1"), result.outputId(), bytes(mean)));
    var deliveries = List.of("A", "B").stream().map(name -> {
      var target = new Target(id(name), new Revision("1"));
      var delivery = new ResultDelivery(result, target, PackageDigest.ofBytes(mean.getBytes(UTF_8)));
      return new PartitionUpdate.Output(delivery, bytes(mean));
    }).toList();

    return new Step(position, Kind.INPUT, trigger, source, List.of(change), points, downstream, deliveries);
  }

  static class Access implements PartitionJournal.Access {
    @Override public void requireWriter(Permit permit) {}
    @Override public void requireAccepted(PartitionBatch batch) {}
  }
}
