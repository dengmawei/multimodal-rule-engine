package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.plan.WorkerPreparation.Command;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.worker.application.PreparationLedger.PreparedExecution;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 持有已打开的业务实例。候选输出仅在本轮返回，任何节点失败都丢弃整轮。 */
final class PreparedSampleRun implements PreparedExecution {
  record Node(Operator operator,OperatorExecutionContext context,ClassLoader plugin) {}

  private final Command command;
  private final Map<Identity,Node> nodes;
  private final AutoCloseable resources;
  private final AppendEventJsonCodec codec=new AppendEventJsonCodec();
  private SampleRound.Work lastWork;
  private SampleRound.Result lastResult;
  private boolean closing;

  PreparedSampleRun(Command command,Map<Identity,Node> nodes,AutoCloseable resources) {
    this.command=command;
    this.nodes=Map.copyOf(nodes);
    this.resources=resources;
  }

  @Override public synchronized SampleRound.Result execute(SampleRound.Work work,InitialUnitPreparation.Layout layout) {
    var route=SampleRound.Route.from(command.plan());
    var first=codec.decode(work.event());
    codec.requireContract(first,route.input().edge().contract());
    var template=layout.units().stream().filter(candidate -> candidate.stageId().equals(work.stageId()))
        .findFirst().orElseThrow(() -> new IllegalStateException("WORKER_ROUND_TARGET_MISMATCH"));
    var unit=template;
    Map<String,String> workingState=null;
    if (route.keyed()) {
      var domain=route.stage().demands().partition().keyDomain().value();
      var digest=SampleState.key(domain,first.entityKey());
      if (work.state()==null || !work.state().keyDomain().equals(domain) || !work.state().keyDigest().equals(digest))
        throw new IllegalStateException("WORKER_ROUND_STATE_KEY_MISMATCH");
      unit=InitialUnitPreparation.Unit.keyed(command.runScope(),command.runId(),template.stageId(),template.role(),
          command.workerId(),command.sessionId(),domain,digest);
      var declarations=new HashMap<String,io.gewu.platform.sdk.StateDescriptor>();
      command.plan().nodes().stream().filter(spec -> spec.resolved().nodeId().equals(route.stage().nodeIds().get(0)))
          .findFirst().orElseThrow().resolved().stateDescriptors().forEach(d -> declarations.put(d.stateName(),d));
      SampleState.requireValues(declarations,work.state());
      workingState=new TreeMap<>(work.state().values());
    } else if (work.state()!=null) throw new IllegalStateException("WORKER_ROUND_STATE_KEY_MISMATCH");
    if (closing || !route.stage().stageId().value().equals(work.stageId()) || !unit.unitId().equals(work.unitId())
        || !layout.digest().equals(work.layoutDigest())) throw new IllegalStateException("WORKER_ROUND_TARGET_MISMATCH");
    if (lastWork!=null && lastWork.sequence()==work.sequence()) {
      if (!lastWork.equals(work)) throw new IllegalStateException("WORKER_ROUND_CONFLICT");
      return lastResult;
    }
    int expected=lastWork==null ? command.firstSamplePosition() : lastWork.sequence()+1;
    if (work.sequence()!=expected || (lastWork!=null && lastWork.unitId().equals(work.unitId()) && (!lastWork.permitId().equals(work.permitId())
        || !lastWork.commitBranchId().equals(work.commitBranchId()) || lastWork.ownerEpoch()!=work.ownerEpoch())))
      throw new IllegalStateException("WORKER_ROUND_CONFLICT");

    var events=List.of(first);
    var inputs=new ArrayList<>(route.internal());
    inputs.add(0,route.input().edge());
    var outputs=new ArrayList<>(route.internal());
    outputs.add(route.output().edge());
    var clock=new PublicValue.TimestampValue(work.observedMillis()/1000,(int)(work.observedMillis()%1000)*1_000_000);
    for (int i=0;i<inputs.size();i++) {
      var input=inputs.get(i);
      var output=outputs.get(i);
      var node=Objects.requireNonNull(nodes.get(input.to().nodeId()));
      var next=new ArrayList<EventRecord>();
      int bytes=0;
      for (int ordinal=0;ordinal<events.size();ordinal++) {
        var event=events.get(ordinal);
        final int inputOrdinal=ordinal;
        var collected=new ArrayList<EventRecord>();
        node.context().enter(event,clock,workingState);
        try (var invocation=new PluginInvocationScope(node.plugin())) {
          var view=node.context().current();
          node.operator().onEvent(new InputEvent(input.to().portId().value(),event),(port,value) -> {
            view.kind(); // 保留的 Collector 和跨线程调用必须失败。
            if (!output.from().portId().value().equals(port) || collected.size()>=SampleRound.MAX_OUTPUTS)
              throw new IllegalArgumentException("WORKER_ROUND_OUTPUT_PORT_OR_LIMIT");
            var produced=new EventRecord(new Identity(SampleRound.outputEventId(work,input.to().nodeId().value(),
                inputOrdinal,collected.size())),value,Map.of("parent",event.eventId()));
            codec.requireContract(produced,output.contract());
            collected.add(produced);
          });
        } finally {
          node.context().exit();
        }
        for (var item : collected) {
          bytes+=codec.encode(item).getBytes(StandardCharsets.UTF_8).length;
          if (next.size()>=SampleRound.MAX_OUTPUTS || bytes>SampleRound.MAX_EVENT_BYTES)
            throw new IllegalArgumentException("SAMPLE_ROUND_OUTPUT_LIMIT");
          next.add(item);
        }
      }
      events=next;
    }
    var result=SampleRound.Result.of(work,events.stream().map(codec::encode).toList(),
        work.state()==null ? null : work.state().withValues(workingState));
    lastWork=work;
    lastResult=result;
    return result;
  }

  @Override public synchronized void close() throws Exception {
    closing=true;
    resources.close();
  }
}
