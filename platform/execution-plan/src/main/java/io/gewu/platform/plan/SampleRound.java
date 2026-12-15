package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.gewu.platform.plan.ExecutionPlan.*;

/** 首批同步追加型阶段的控制/Worker 协议。Worker 返回候选结果，提交权留在控制面。 */
public final class SampleRound {
  private SampleRound() {}

  public static final int MAX_EVENT_BYTES = 32_768;
  public static final int MAX_OUTPUTS = 32;
    public static final int MAX_REQUEST_BYTES = 524_288;

  public record Route(StageSpec stage,ExchangeSpec input,List<EdgeSpec> internal,ExchangeSpec output,NodeSpec sink) {
    public Route { internal=List.copyOf(internal); }

    public static Route from(ExecutionPlan plan) {
      if (plan.stages().size()!=3 || plan.exchanges().size()!=2 || !plan.terminals().isEmpty()) throw unsupported();
      var source = stage(plan,Role.SOURCE);
      var operator = stage(plan,Role.OPERATOR);
      var sink = stage(plan,Role.SINK);
      if (source.nodeIds().size()!=1 || sink.nodeIds().size()!=1) throw unsupported();
      boolean keyed=operator.demands().partition().keyDomain()!=null;
      var input = exchange(plan,source,operator,keyed ? Mode.KEY_BY : Mode.FORWARD);
      var output = exchange(plan,operator,sink,keyed ? Mode.REBALANCE : Mode.FORWARD);
      var nodes = operator.nodeIds();
      if (nodes.isEmpty() || (keyed && nodes.size()!=1) || operator.internalEdges().size()!=nodes.size()-1
          || !input.edge().to().nodeId().equals(nodes.get(0))
          || !output.edge().from().nodeId().equals(nodes.get(nodes.size()-1))) throw unsupported();
      var internal = new ArrayList<EdgeSpec>();
      for (int i=1;i<nodes.size();i++) {
        var from=nodes.get(i-1);
        var to=nodes.get(i);
        internal.add(operator.internalEdges().stream().filter(e -> e.from().nodeId().equals(from) && e.to().nodeId().equals(to))
            .findFirst().orElseThrow(SampleRound::unsupported));
      }
      var sinkNode=plan.nodes().stream().filter(n -> n.role()==Role.SINK && n.resolved().nodeId().equals(sink.nodeIds().get(0)))
          .findFirst().orElseThrow(SampleRound::unsupported);
      return new Route(operator,input,internal,output,sinkNode);
    }

    private static StageSpec stage(ExecutionPlan plan,Role role) {
      return plan.stages().stream().filter(s -> s.role()==role).findFirst().orElseThrow(SampleRound::unsupported);
    }

    public boolean keyed() { return stage.demands().partition().keyDomain()!=null; }

    private static ExchangeSpec exchange(ExecutionPlan plan,StageSpec from,StageSpec to,Mode mode) {
      return plan.exchanges().stream().filter(e -> e.mode()==mode && e.fromStage().equals(from.stageId())
          && e.toStage().equals(to.stageId())).findFirst().orElseThrow(SampleRound::unsupported);
    }
  }

  public record Work(String commandId,String sessionId,String runId,String commandDigest,String layoutDigest,
      String stageId,String unitId,String permitId,String commitBranchId,long ownerEpoch,int sequence,
      String deliveryId,String eventDigest,String event,long observedMillis,SampleState.Image state) {
    public Work(String commandId,String sessionId,String runId,String commandDigest,String layoutDigest,
        String stageId,String unitId,String permitId,String commitBranchId,long ownerEpoch,int sequence,
        String deliveryId,String eventDigest,String event,long observedMillis) {
      this(commandId,sessionId,runId,commandDigest,layoutDigest,stageId,unitId,permitId,commitBranchId,ownerEpoch,sequence,
          deliveryId,eventDigest,event,observedMillis,null);
    }
    public Work {
      for (String value : List.of(commandId,sessionId,runId,stageId,unitId,permitId,commitBranchId,deliveryId)) new Identity(value);
      for (String value : List.of(commandDigest,layoutDigest,eventDigest)) new PackageDigest(value);
      if (ownerEpoch<1 || sequence<1 || sequence>256 || observedMillis<0
          || bytes(event)>MAX_EVENT_BYTES || !eventDigest.equals(hash(event)))
        throw new IllegalArgumentException("SAMPLE_ROUND_INPUT_INVALID");
    }

    public String digest() {
      String base=String.join("\n","sample-round-v1",commandId,sessionId,runId,commandDigest,layoutDigest,stageId,
          unitId,permitId,commitBranchId,Long.toString(ownerEpoch),Integer.toString(sequence),deliveryId,eventDigest,
          Long.toString(observedMillis));
      return hash(state==null ? base : base+"\n"+state.digest());
    }
  }

  public record Result(String workDigest,List<String> events,String outputDigest,SampleState.Image state) {
    public Result(String workDigest,List<String> events,String outputDigest) { this(workDigest,events,outputDigest,null); }
    public Result {
      new PackageDigest(workDigest);
      new PackageDigest(outputDigest);
      events=List.copyOf(events);
      if (events.size()>MAX_OUTPUTS || events.stream().mapToLong(SampleRound::bytes).sum()>MAX_EVENT_BYTES)
        throw new IllegalArgumentException("SAMPLE_ROUND_OUTPUT_LIMIT");
    }

    public static Result of(Work work,List<String> events) {
      return of(work,events,null);
    }

    public static Result of(Work work,List<String> events,SampleState.Image state) {
      return new Result(work.digest(),events,outputHash(events),state);
    }

    public void require(Work work) {
      if (!workDigest.equals(work.digest()) || !outputDigest.equals(outputHash(events))
          || (work.state()==null ? state!=null : !work.state().sameBasis(state)))
        throw new IllegalArgumentException("SAMPLE_ROUND_RESULT_MISMATCH");
    }
  }

  public static String outputEventId(Work work,String node,int inputOrdinal,int outputOrdinal) {
    return "event-"+hash(String.join("\n","sample-output-v1",work.unitId(),work.deliveryId(),node,
        Integer.toString(inputOrdinal),Integer.toString(outputOrdinal))).substring(7);
  }

  public static String framePrefix(String previous,Work work,Result result) {
    String base=String.join("\n","sample-frame-v1",previous,work.digest(),result.outputDigest());
    return hash(result.state()==null ? base : base+"\n"+result.state().digest());
  }

  private static String outputHash(List<String> events) {
    var parts = new ArrayList<String>();
    parts.add("sample-output-list-v1");
    events.forEach(event -> parts.add(hash(event)));
    return hash(String.join("\n",parts));
  }

  private static int bytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }
  public static String hash(String value) { return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value(); }
  private static IllegalArgumentException unsupported() { return new IllegalArgumentException("SAMPLE_EXECUTION_ROUTE_UNSUPPORTED"); }
}
