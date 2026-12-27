package io.gewu.platform.worker.commit;

import static io.gewu.platform.worker.commit.TemperatureLoad.*;
import static io.gewu.platform.worker.delivery.DeliveryEndpoint.Finding.*;
import static io.gewu.platform.worker.delivery.TargetDelivery.Operation.LOOKUP;
import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.PartitionUpdate;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.delivery.DeliveryEndpoint;
import io.gewu.platform.worker.delivery.TargetDelivery;
import io.gewu.platform.worker.delivery.TargetDelivery.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** 单独用旧负载的实际均温正文构造 v2 交付样本。计算原批、存储和权威查询受控，不转换 v1 提交证明。 */
public final class TemperatureTargetCheck extends TargetFixture {
  private final Map<Identity, byte[]> bodies = new HashMap<>();

  private TemperatureTargetCheck() throws IOException {}

  @Override public int size(Target target) { return bodies.get(target.payloadRef()).length; }
  @Override public byte[] read(Target target) { return bodies.get(target.payloadRef()).clone(); }

  private Target bind(Target source, Identity key) {
    return new Target(source.targetId(), source.bindingVersion(), key, PackageDigest.ofBytes(bodies.get(key)));
  }

  private void run(Path file) throws Exception {
    var load = new TemperatureLoad(false);
    var targets = List.of(target(left), target(right));
    var rows = new ArrayList<Calculation>();
    for (int offset = 0; offset < DEVICES + 200; offset++) {
      var computed = load.compute(offset, load.payload(offset), start.partition().runScope(), targets);
      if (offset < DEVICES) continue;
      var step = computed.step();
      var key = new Identity("mean-" + offset);
      bodies.put(key, PartitionUpdate.decode(step.deliveries().get(0).payload()));
      rows.add(calculation(step.trigger().groupId().value(), key.value(), bind(a.target(), key), bind(b.target(), key)));
    }
    var ref = add(start, rows.toArray(Calculation[]::new));
    var limit = new Limits(200, 1 << 20);
    var shared = new Limits(400, 2 << 20);
    var lost = new HashSet<RuntimeDelivery>();
    try (var healthy = new ReceiptPeer(target(left)); var peer = new ReceiptPeer(target(right))) {
      var routes = Map.of(left, new Route(new DeliveryEndpoint.Http(healthy.batchClient()), limit, limit),
          right, new Route(new DeliveryEndpoint.Http(peer.batchClient()), limit, limit));
      try (var log = journal(1)) {
        var delivery = new TargetDelivery(log, this, shared, routes);
        delivery.scan(reserve(delivery, ref));
        peer.fault = ReceiptPeer.Fault.LOST;
        for (var result : delivery.pollBatch(right, 50)) {
          assertEquals(UNKNOWN, result.evidence().finding());
          assertTrue(lost.add(result.attempt()));
        }
        assertEquals(50, lost.size());
        for (int i = 0; i < 4; i++) {
          var confirmed = delivery.pollBatch(left, 50);
          assertEquals(50, confirmed.size());
          for (var result : confirmed) assertEquals(CONFIRMED, result.evidence().finding());
        }
        assertEquals(200, delivery.status(left).confirmed());
        assertEquals(50, delivery.status(right).unknown());
        assertEquals(start, log.releaseThrough());
      }

      // 换交付代次后先查全部原尝试，不移动计算边界、不为未知责任重发正文。
      peer.fault = ReceiptPeer.Fault.NONE;
      try (var log = journal(2)) {
        var delivery = new TargetDelivery(log, this, shared, routes);
        assertEquals(50, delivery.status(right).unknown());
        while (!lost.isEmpty()) {
          var result = delivery.poll(right, LOOKUP).orElseThrow();
          assertEquals(CONFIRMED, result.evidence().finding());
          assertTrue(lost.remove(result.attempt()));
        }
        while (delivery.status(right).confirmed() < 200) {
          var batch = delivery.pollBatch(right, 50);
          assertFalse(batch.isEmpty());
          for (var result : batch) assertEquals(CONFIRMED, result.evidence().finding());
        }
        assertEquals(ref, log.releaseThrough());
        assertEquals(new Usage(0, 0), delivery.backlog());
        assertEquals(50, peer.requests.size());
        for (var request : peer.requests) {
          assertEquals("GET", request.method());
          assertEquals("", request.payload());
          assertEquals(peer.effects.get(request.effectId()).attemptId(), request.attemptId());
        }
        for (var side : List.of(healthy, peer)) {
          assertEquals(200, side.effects.size());
          assertEquals(4, side.posts.get());
        }
        Files.writeString(file, WorkerPreparationCodec.write(Map.of("original", ref,
            "A", delivery.status(left), "B", delivery.status(right), "released", log.releaseThrough(),
            "postsA", healthy.posts.get(), "postsB", peer.posts.get(), "queries", peer.requests)));
      }
    }
  }

  public static void main(String[] args) throws Exception {
    new TemperatureTargetCheck().run(Path.of(args[0]));
  }
}
