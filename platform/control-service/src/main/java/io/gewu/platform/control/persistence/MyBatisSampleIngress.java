package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleIngress;
import io.gewu.platform.control.domain.SampleIngress.*;
import io.gewu.platform.control.domain.SampleInput;
import io.gewu.platform.control.domain.SampleTermination;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.SampleState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 共址来源与入口适配。调用方持有启动行锁，整个接管步骤使用同一 InnoDB 事务。 */
final class MyBatisSampleIngress {
  private final RunStartMapper mapper;
  private final AppendEventJsonCodec codec=new AppendEventJsonCodec();

  MyBatisSampleIngress(RunStartMapper mapper) { this.mapper=mapper; }

  Ready register(Row run,Registration candidate) {
    var existing = mapper.ingressSource(run);
    if (existing!=null) {
      if (!existing.equals(candidate.source()) || !mapper.ingressLanes(run).equals(candidate.lanes())
          || !mapper.sampleKeyRoutes(run).equals(candidate.keys()))
        throw new RunStartException("SAMPLE_INGRESS_ALREADY_FIXED",409);
      return ready(run,existing);
    }
    updated(mapper.insertIngressSource(candidate.source()));
    for (var lane : candidate.lanes()) updated(mapper.insertIngressLane(lane));
    for (var key : candidate.keys()) updated(mapper.insertSampleKeyRoute(key));
    for (String unit : candidate.lanes().stream().map(Lane::targetUnitId).sorted().distinct().toList())
      updated(mapper.insertUnitInbox(new Inbox(run.operationId(),unit,1,0)));
    return ready(run,candidate.source());
  }

  Ready ready(Row run) {
    var source = mapper.ingressSource(run);
    if (source==null) throw new RunStartException("SAMPLE_INGRESS_NOT_FOUND",404);
    return ready(run,source);
  }

  private Ready ready(Row run,Source source) {
    return ready(run,source,"SAMPLE_INGRESS_REGISTRATION_INCOMPLETE");
  }

  private Ready ready(Row run,Source source,String incompleteCode) {
    var lanes = mapper.ingressLanes(run);
    var inboxes = mapper.unitInboxes(run);
    if (lanes.isEmpty() || !lanes.stream().map(Lane::targetUnitId).distinct().sorted().toList()
        .equals(inboxes.stream().map(Inbox::unitId).toList()))
      throw new RunStartException(incompleteCode,409);
    return new Ready(source,lanes,inboxes,"READY");
  }

  record RecoveryInput(Source source,List<Delivery> deliveries) {}

  RecoveryInput recoveryInput(Row run) {
    var source=mapper.ingressSource(run);
    var manifest=mapper.sampleSource(run);
    if (source==null || manifest==null) throw cursor("MISSING");
    if (!source.runScope().equals(run.runScope()) || !manifest.manifestDigest().equals(source.manifestDigest())
        || source.acceptedPosition()>manifest.recordCount()) throw cursor("CHANGED");
    var registered=ready(run,source,"SAMPLE_RECOVERY_INPUT_CURSOR_MISSING");
    if (mapper.inboxDeliveryCount(run)!=source.acceptedPosition()) throw cursor("MISSING");
    var lanes=registered.lanes().stream().collect(Collectors.toMap(Lane::laneId,Function.identity()));
    var inboxes=registered.inboxes().stream().collect(Collectors.toMap(Inbox::unitId,Function.identity()));
    var edgePositions=new HashMap<String,Long>();
    var unitPositions=new HashMap<String,Long>();
    var deliveries=new ArrayList<Delivery>();
    // 原来源游标、每条投递及两个序号域必须互相印证。确认帧自己不能证明入口已接管。
    for (int position=1;position<=source.acceptedPosition();position++) {
      var receipt=recoveryReceipt(run,source,position);
      if (receipt.deliveries().size()!=1) throw cursor("CHANGED");
      var delivery=receipt.deliveries().get(0);
      var lane=lanes.get(delivery.laneId());
      var inbox=inboxes.get(delivery.targetUnitId());
      if (lane==null || inbox==null || !lane.targetUnitId().equals(inbox.unitId()) || delivery.sourcePosition()!=position
          || delivery.inboxEpoch()!=inbox.inboxEpoch() || delivery.edgeSequence()!=edgePositions.merge(lane.laneId(),1L,Long::sum)
          || delivery.unitSequence()!=unitPositions.merge(inbox.unitId(),1L,Long::sum)) throw cursor("CHANGED");
      deliveries.add(delivery);
    }
    var termination=mapper.sampleTermination(run);
    if (termination!=null && termination.reason()==SampleTermination.Reason.END) {
      if (registered.lanes().size()!=1 || registered.inboxes().size()!=1) throw cursor("CHANGED");
      var lane=registered.lanes().get(0);
      var inbox=registered.inboxes().get(0);
      long edge=edgePositions.merge(lane.laneId(),1L,Long::sum);
      long unit=unitPositions.merge(inbox.unitId(),1L,Long::sum);
      if (termination.cutoff()!=source.acceptedPosition() || !lane.laneId().equals(termination.laneId())
          || !Objects.equals(inbox.inboxEpoch(),termination.inboxEpoch()) || !Objects.equals(edge,termination.edgeSequence())
          || !Objects.equals(unit,termination.unitSequence())) throw cursor("CHANGED");
    }
    if (registered.lanes().stream().anyMatch(lane -> lane.acceptedSequence()!=edgePositions.getOrDefault(lane.laneId(),0L))
        || registered.inboxes().stream().anyMatch(inbox -> inbox.acceptedSequence()!=unitPositions.getOrDefault(inbox.unitId(),0L)))
      throw cursor("CHANGED");
    return new RecoveryInput(source,List.copyOf(deliveries));
  }

  private Receipt recoveryReceipt(Row run,Source source,int position) {
    try { return receipt(run,source,position); }
    catch (RunStartException unavailable) {
      if (unavailable.code().equals("SAMPLE_INPUT_MATERIAL_NOT_FOUND")
          || unavailable.code().equals("SAMPLE_INGRESS_ACCEPTANCE_INCOMPLETE")) throw cursor("MISSING");
      throw unavailable;
    }
  }

  private static RunStartException cursor(String reason) {
    return new RunStartException("SAMPLE_RECOVERY_INPUT_CURSOR_"+reason,409);
  }

  Receipt accept(Row run,Source source,int position) {
    var manifest = Objects.requireNonNull(mapper.sampleSource(run));
    if (!manifest.manifestDigest().equals(source.manifestDigest()) || !run.runScope().equals(source.runScope()))
      throw new IllegalStateException("SAMPLE_INGRESS_SOURCE_BINDING_MISMATCH");
    if (position<1 || position>manifest.recordCount()) throw new RunStartException("SAMPLE_POSITION_NOT_FOUND",404);
    if (position<=source.acceptedPosition()) return receipt(run,source,position);
    SampleIngress.requireNext(source.acceptedPosition(),position);
    var event = Objects.requireNonNull(mapper.sampleRecord(run,position));
    SampleIngress.verifyMaterial(event);
    var lanes = selectedLanes(run,event);
    if (lanes.isEmpty()) throw new IllegalStateException("SAMPLE_INGRESS_LANES_MISSING");
    for (var lane : lanes) {
      var inbox = Objects.requireNonNull(mapper.unitInbox(run,lane.targetUnitId()));
      var delivery = SampleIngress.delivery(lane,inbox,event,Math.incrementExact(lane.acceptedSequence()));
      // 投递身份、原载荷引用和两个序号域一起提交。重复接管只查原记录。
      updated(mapper.insertInboxDelivery(delivery));
      updated(mapper.advanceIngressLane(lane,delivery.edgeSequence()));
      updated(mapper.advanceUnitInbox(inbox,delivery.unitSequence()));
    }
    updated(mapper.advanceIngressSource(source,position));
    return receipt(run,new Source(source.operationId(),source.runScope(),source.gateDecisionId(),source.layoutDigest(),
        source.manifestDigest(),source.sourceEpoch(),position),position);
  }

  Receipt receipt(Row run,int position) {
    var source = mapper.ingressSource(run);
    if (source==null) throw new RunStartException("SAMPLE_INGRESS_NOT_FOUND",404);
    return receipt(run,source,position);
  }

  private Receipt receipt(Row run,Source source,int position) {
    if (position<1 || position>source.acceptedPosition()) throw new RunStartException("SAMPLE_POSITION_NOT_ACCEPTED",404);
    var event = mapper.sampleRecord(run,position);
    if (event==null) throw new RunStartException("SAMPLE_INPUT_MATERIAL_NOT_FOUND",409);
    SampleIngress.verifyMaterial(event);
    List<Delivery> deliveries = mapper.inboxDeliveries(run,position);
    var laneIds = selectedLanes(run,event).stream().map(Lane::laneId).toList();
    if (deliveries.isEmpty() || !laneIds.equals(deliveries.stream().map(Delivery::laneId).toList())
        || deliveries.stream().anyMatch(item -> !event.eventDigest().equals(item.eventDigest()) || !event.eventId().equals(item.eventId())))
      throw new RunStartException("SAMPLE_INGRESS_ACCEPTANCE_INCOMPLETE",409);
    return new Receipt(position,deliveries,"DURABLE_ACCEPTED");
  }

  private List<Lane> selectedLanes(Row run,SampleInput.StoredRecord event) {
    var routes=mapper.sampleKeyRoutes(run);
    var lanes=mapper.ingressLanes(run);
    if (routes.isEmpty()) return lanes;
    var key=SampleState.key(routes.get(0).keyDomain(),codec.decode(event.eventPayload()).entityKey());
    var route=routes.stream().filter(found -> found.keyDigest().equals(key)).findFirst()
        .orElseThrow(() -> new RunStartException("SAMPLE_KEY_ROUTE_NOT_REGISTERED",409));
    var lane=lanes.stream().filter(found -> found.laneId().equals(route.laneId()) && found.targetUnitId().equals(route.unitId()))
        .findFirst().orElseThrow(() -> new IllegalStateException("SAMPLE_KEY_LANE_MISMATCH"));
    return List.of(lane);
  }

  private static void updated(int actual) {
    if (actual!=1) throw new IllegalStateException("SAMPLE_INGRESS_CONDITIONAL_WRITE_FAILED");
  }
}
