package io.gewu.platform.control.persistence;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.domain.InitialRunAuthority.Gate;
import io.gewu.platform.control.domain.RunStart.Phase;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.SampleDelivery;
import io.gewu.platform.control.domain.SampleDelivery.*;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleTermination;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 和捕获记录同库，发送许可、目标确认和审计按交付身份持久化。 */
final class MyBatisSampleDelivery {
  private static final Set<String> ACTIVE_GATES=Set.of(Gate.RUNNING,Gate.PAUSING,Gate.PAUSED);
  private final RunStartMapper mapper;
  private final Target configured;

  MyBatisSampleDelivery(RunStartMapper mapper,Target configured) {
    this.mapper=mapper;
    this.configured=configured;
  }

  void bind(Row run,String sinkProfile) {
    if (!SampleDelivery.CONNECTOR_PROFILE.equals(sinkProfile)) return;
    if (binding(run)!=null) return;
    if (configured==null) throw conflict("SAMPLE_DELIVERY_TARGET_DISABLED");
    changed(mapper.insertSampleDeliveryBinding(new Binding(run.runScope(),run.runSpecFingerprint(),
        configured.targetId(),configured.targetDigest())));
    audit(run,"SAMPLE_DELIVERY_BOUND");
  }

  void capture(Row run,String sinkProfile,SampleExecution.Effect effect) {
    if (!SampleDelivery.CONNECTOR_PROFILE.equals(sinkProfile)) return;
    requireBinding(run);
    // 和 R 以后捕获记录同事务落库，冻结或续跑前保持原效果、载荷和目标绑定。
    changed(mapper.insertSampleDelivery(new Effect(run.runScope(),effect.effectId(),effect.operationId(),
        effect.sourcePosition(),effect.outputPosition(),effect.eventDigest(),State.PENDING,null,0,null)));
  }

  boolean bound(Row run) { return binding(run)!=null; }

  Summary summary(Row run) {
    var binding=binding(run);
    if (binding==null) return new Summary(null,0,null);
    var cutoff=terminalCutoff(run);
    int pending=mapper.samplePendingDeliveryCount(run,cutoff);
    return new Summary(binding.targetId(),pending,pending==0 ? null : mapper.firstPendingDelivery(run,cutoff));
  }

  Progress read(Row run,String effectId) { return requireEffect(run,effectId,false).progress(); }

  Work authorize(Row run,String effectId,Mode mode) {
    requireGate(run,mode);
    return work(requireBinding(run),requireEffect(run,effectId,false));
  }

  Work reserve(Row run,Work original,Mode mode) {
    // 旧运行门和排空决定在运行行锁下裁决。跨 runId 仍锁定同一范围的最早待交付项。
    requireGate(run,mode);
    String first=mapper.lockFirstPendingDelivery(run,terminalCutoff(run));
    var before=requireEffect(run,original.effect().effectId(),true);
    var present=work(requireBinding(run),before);
    requireSameEffect(original,present);
    if (before.state()==State.ACKNOWLEDGED) return present;
    if (!before.effectId().equals(first)) throw conflict("SAMPLE_DELIVERY_ORDER_BLOCKED");
    if (!before.equals(original.effect())) throw conflict("SAMPLE_DELIVERY_ATTEMPT_CHANGED");
    // 先记可能已经发送的尝试，再允许网络动作。调用返回前进程退出，下一次会先查原效果。
    changed(mapper.reserveSampleDelivery(before,id()));
    audit(run,"SAMPLE_DELIVERY_ATTEMPT_RESERVED");
    return work(present.binding(),requireEffect(run,before.effectId(),true));
  }

  Progress acknowledge(Row run,Work original,Receipt receipt) {
    var current=requireEffect(run,original.effect().effectId(),true);
    var present=work(requireBinding(run),current);
    requireSameEffect(original,present);
    receipt.require(present);
    // 已有尝试的权威确认可以在停止后结算，只写交付元数据。
    if (current.state()==State.ACKNOWLEDGED) {
      if (!receipt.receiptId().equals(current.receiptId())) throw conflict("SAMPLE_DELIVERY_RECEIPT_CHANGED");
      return current.progress();
    }
    if (current.state()!=State.UNKNOWN) throw conflict("SAMPLE_DELIVERY_ATTEMPT_NOT_FOUND");
    changed(mapper.acknowledgeSampleDelivery(current,receipt.receiptId()));
    audit(run,"SAMPLE_DELIVERY_ACKNOWLEDGED");
    return requireEffect(run,current.effectId(),true).progress();
  }

  private void requireGate(Row run,Mode mode) {
    var gate=mapper.gate(run);
    boolean permitted=gate!=null && switch (mode) {
      case ACTIVE -> run.phase()==Phase.PREPARED && activeDeliveryAllowed(run,gate);
      case STOPPED_RECONCILIATION -> run.phase()==Phase.STOPPED && Gate.CLOSED.equals(gate.mode());
    };
    if (!permitted) throw conflict("SAMPLE_DELIVERY_GATE_CLOSED");
  }

  private boolean activeDeliveryAllowed(Row run,Gate gate) {
    if (ACTIVE_GATES.contains(gate.mode())) return true;
    if (!Gate.DRAINING.equals(gate.mode())) return false;
    // END 有待交付就保持排空；STOP 接纳后关闭新派发，原在途确认仍可结算。
    var termination=mapper.sampleTermination(run);
    return termination!=null && termination.reason()==SampleTermination.Reason.END;
  }

  private Binding binding(Row run) {
    var binding=mapper.sampleDeliveryBinding(run);
    if (binding!=null && !binding.runSpecFingerprint().equals(run.runSpecFingerprint()))
      throw conflict("SAMPLE_DELIVERY_BINDING_CHANGED");
    return binding;
  }

  private Binding requireBinding(Row run) {
    var binding=binding(run);
    if (binding==null) throw new RunStartException("SAMPLE_DELIVERY_BINDING_NOT_FOUND",404);
    return binding;
  }

  private Effect requireEffect(Row run,String effectId,boolean lock) {
    new Identity(effectId);
    var effect=lock ? mapper.lockSampleDelivery(run,effectId) : mapper.sampleDelivery(run,effectId);
    if (effect==null) throw new RunStartException("SAMPLE_DELIVERY_EFFECT_NOT_FOUND",404);
    var cutoff=terminalCutoff(run);
    if (cutoff!=null && effect.sourcePosition()>cutoff) throw conflict("SAMPLE_DELIVERY_STOP_CUTOFF");
    return effect;
  }

  private Integer terminalCutoff(Row run) {
    if (run.phase()!=Phase.STOPPED && run.phase()!=Phase.COMPLETED) return null;
    var termination=mapper.sampleTermination(run);
    if (termination==null) throw conflict("SAMPLE_DELIVERY_TERMINATION_NOT_FOUND");
    // 续跑共享效果账本。旧停止操作只能看到、接续自己的终止切点。
    return termination.cutoff();
  }

  private Work work(Binding binding,Effect effect) {
    var payload=mapper.sampleDeliveryPayload(effect);
    if (payload==null || !effect.payloadDigest().equals(SampleDelivery.hash(payload)))
      throw conflict("SAMPLE_DELIVERY_MATERIAL_CHANGED");
    return new Work(binding,effect,payload);
  }

  private static void requireSameEffect(Work original,Work present) {
    if (!original.binding().equals(present.binding()) || !original.effect().effectId().equals(present.effect().effectId())
        || !Objects.equals(original.effect().payloadDigest(),present.effect().payloadDigest()))
      throw conflict("SAMPLE_DELIVERY_MATERIAL_CHANGED");
  }

  private void audit(Row run,String code) { changed(mapper.audit(id(),run,code)); }
  private static String id() { return UUID.randomUUID().toString(); }
  private static RunStartException conflict(String code) { return new RunStartException(code,409); }
  private static void changed(int rows) {
    if (rows!=1) throw conflict("SAMPLE_DELIVERY_WRITE_CONFLICT");
  }
}
