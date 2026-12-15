package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.InitialUnitPreparation;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 来源路由及入箱记录。来源位置、Lane 序号及 Unit 合并序号各自独立。 */
public final class SampleIngress {
  private SampleIngress() {}

  public record Source(String operationId,String runScope,String gateDecisionId,String layoutDigest,
      String manifestDigest,int sourceEpoch,int acceptedPosition) {}

  public record Lane(String operationId,String laneId,String sourceUnitId,String edgeId,String exchangeId,
      String targetUnitId,String inputPortId,long acceptedSequence) {
    public static Lane initial(String operationId,String scope,String source,String edge,String exchange,
        String target,String port) {
      for (String value : List.of(operationId,scope,source,edge,exchange,target,port)) new Identity(value);
      return new Lane(operationId,identity("lane","source-lane-v1",scope,source,edge,target,port),
          source,edge,exchange,target,port,0);
    }
  }

  public record Inbox(String operationId,String unitId,long inboxEpoch,long acceptedSequence) {}

  public record Delivery(String operationId,int sourcePosition,String eventId,String eventDigest,String laneId,
      String targetUnitId,long edgeSequence,long inboxEpoch,long unitSequence,String deliveryId) {}

  public record KeyRoute(String operationId,String keyDomain,String keyDigest,String laneId,String unitId) {}

  public record Registration(Source source,List<Lane> lanes,List<KeyRoute> keys) {
    public Registration(Source source,List<Lane> lanes) { this(source,lanes,List.of()); }
    public Registration { lanes=List.copyOf(lanes); keys=List.copyOf(keys); }
  }

  public record Ready(Source source,List<Lane> lanes,List<Inbox> inboxes,String state) {
    public Ready {
      lanes=List.copyOf(lanes);
      inboxes=List.copyOf(inboxes);
    }
  }

  public record Receipt(int sourcePosition,List<Delivery> deliveries,String state) {
    public Receipt { deliveries=List.copyOf(deliveries); }
  }

  public static Registration register(SampleInput.Source source, InitialRunAuthority.Gate gate,
      InitialUnitPreparation.Layout layout,ExecutionPlan plan) {
    if (!gate.operationId().equals(source.operationId()) || !gate.runScope().equals(source.runScope())
        || !gate.layoutDigest().equals(layout.digest()))
      throw new IllegalStateException("SAMPLE_INGRESS_TOPOLOGY_MISMATCH");
    var exchanges = new HashMap<String, ExecutionPlan.ExchangeSpec>();
    plan.exchanges().forEach(exchange -> exchanges.put(exchange.exchangeId().value(),exchange));
    var lanes = new ArrayList<Lane>();
    for (var binding : layout.lanes()) {
      var exchange = Objects.requireNonNull(exchanges.get(binding.exchangeId()));
      var original = exchange.edge().from();
      if (!source.sourceNodeId().equals(original.nodeId().value()) || !source.sourcePortId().equals(original.portId().value()))
        continue;
      if (!source.unitId().equals(binding.fromUnitId())) throw new IllegalStateException("SAMPLE_INGRESS_SOURCE_UNIT_MISMATCH");
      lanes.add(Lane.initial(source.operationId(),source.runScope(),binding.fromUnitId(),exchange.edge().edgeId().value(),
          binding.exchangeId(),binding.toUnitId(),binding.toPortId()));
    }
    if (lanes.isEmpty()) throw new RunStartException("SAMPLE_INGRESS_LANES_MISSING",409);
    lanes.sort(Comparator.comparing(Lane::laneId));
    return new Registration(new Source(source.operationId(),source.runScope(),gate.decisionId(),layout.digest(),
        source.manifestDigest(),1,0),lanes);
  }

  public static void requireNext(int accepted,int proposed) {
    if (proposed!=accepted+1) throw new RunStartException("SAMPLE_INGRESS_GAP",409);
  }

  public static Delivery delivery(Lane lane,Inbox inbox,SampleInput.StoredRecord event,long edgeSequence) {
    if (!inbox.unitId().equals(lane.targetUnitId()) || !inbox.operationId().equals(lane.operationId())
        || edgeSequence!=Math.incrementExact(lane.acceptedSequence()))
      throw new IllegalArgumentException("SAMPLE_INGRESS_INBOX_BINDING_MISMATCH");
    var deliveryId = identity("delivery","sample-delivery-v1",lane.laneId(),Integer.toString(event.sourcePosition()),event.eventId());
    return new Delivery(lane.operationId(),event.sourcePosition(),event.eventId(),event.eventDigest(),lane.laneId(),
        inbox.unitId(),edgeSequence,inbox.inboxEpoch(),Math.incrementExact(inbox.acceptedSequence()),deliveryId);
  }

  public static void verifyMaterial(SampleInput.StoredRecord record) {
    String digest = PackageDigest.ofBytes(record.eventPayload().getBytes(StandardCharsets.UTF_8)).value();
    if (!digest.equals(record.eventDigest())) throw new IllegalStateException("SAMPLE_INGRESS_PAYLOAD_MISMATCH");
  }

  private static String identity(String prefix,String... parts) {
    var digest = PackageDigest.ofBytes(String.join("\n",parts).getBytes(StandardCharsets.UTF_8)).value();
    return prefix+"-"+digest.substring("sha256:".length());
  }
}
