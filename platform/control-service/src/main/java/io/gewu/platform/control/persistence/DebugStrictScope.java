package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStart;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.plan.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 调用者持原运行行锁。调试身份来自服务端冻结的会话；请求前缀仅决定应走的校验路径。 */
final class DebugStrictScope {
  record Receipt(String step,String input,String frameDigest,Long previousClock,long observedMillis) {}
  record Applied(List<Receipt> steps) { public Applied { steps=List.copyOf(steps); } }
  final StrictAsyncMapper mapper;
  final StrictAsyncMapper.BusinessClock state;
  final DebugFixture fixture;
  final Applied applied;

  private DebugStrictScope(StrictAsyncMapper mapper,StrictAsyncMapper.BusinessClock state,DebugFixture fixture) {
    this.mapper=mapper;
    this.state=state;
    this.fixture=fixture;
    this.applied=read(state.steps(),Applied.class);
  }

  static void bind(StrictAsyncMapper mapper,Row run,DebugFixture requested) {
    if (!debugRun(run)) throw conflict("DEBUG_SCOPE_REQUIRED");
    var fixed=fixed(mapper,run);
    if (!fixed.equals(requested)) throw conflict("DEBUG_FIXTURE_CHANGED");
    var clock=mapper.debugClock(run.operationId());
    if (clock==null) {
      if (fixed.initialClockMillis()!=null && fixed.initialClockMillis()<0) throw conflict("DEBUG_CLOCK_INVALID");
      var bound=new StrictAsyncMapper.BusinessClock(run.operationId(),run.runScope(),fixed.digest().value(),
          fixed.initialClockMillis(),false,WorkerPreparationCodec.write(new Applied(List.of())));
      if (mapper.bindClock(bound)!=1) throw conflict("DEBUG_SCOPE_BINDING_CHANGED");
    } else load(mapper,run);
  }

  static DebugStrictScope load(StrictAsyncMapper mapper,Row run) {
    if (!debugRun(run)) return null;
    var fixed=fixed(mapper,run);
    var clock=mapper.debugClock(run.operationId());
    if (clock==null || !run.runScope().equals(clock.runScope()) || !fixed.digest().value().equals(clock.fixtureDigest()))
      throw conflict("DEBUG_SCOPE_BINDING_REQUIRED");
    return new DebugStrictScope(mapper,clock,fixed);
  }
  private static boolean debugRun(Row run) {
    return RunStart.isDebugIdentity(run.requestId()) && RunStart.isDebugIdentity(run.taskId());
  }

  private static DebugFixture fixed(StrictAsyncMapper mapper,Row run) {
    var owner=mapper.fixedFixture(run);
    if (owner==null) throw conflict("DEBUG_SCOPE_BINDING_REQUIRED");
    var fixed=read(owner.fixtureJson(),DebugFixture.class);
    if (!fixed.digest().value().equals(owner.fixtureDigest())) throw conflict("DEBUG_FIXTURE_CHANGED");
    return fixed;
  }

  DebugFixture.Step step(String id,DebugFixture.Kind kind) {
    return fixture.steps().stream().filter(s->s.id().equals(id) && s.kind()==kind).findFirst()
        .orElseThrow(()->conflict("DEBUG_STEP_NOT_FIXED"));
  }
  Receipt receipt(String id) {
    return applied.steps().stream().filter(s->s.step().equals(id)).findFirst().orElse(null);
  }
  StrictAsyncWork.DebugRead released(String delivery) {
    for (var step:fixture.steps()) {
      if (step.kind()!=DebugFixture.Kind.RELEASE_MOCK_RESPONSE || !delivery.equals(step.afterData())) continue;
      var applied=receipt(step.id());
      if (applied!=null) return new StrictAsyncWork.DebugRead(state.fixtureDigest(),step.id(),step.mockArea(),applied.observedMillis());
    }
    return null;
  }
  void apply(Receipt receipt,Long clock) {
    var next=new ArrayList<>(applied.steps());
    next.add(receipt);
    save(clock,state.cancelling(),new Applied(next));
  }
  void cancel() {
    if (!state.cancelling()) save(state.clockMillis(),true,applied);
  }
  void open() {
    if (state.cancelling()) throw conflict("DEBUG_SESSION_CANCELLING");
  }
  private void save(Long clock,boolean cancelling,Applied next) {
    var updated=new StrictAsyncMapper.BusinessClock(state.operationId(),state.runScope(),state.fixtureDigest(),
        clock,cancelling,WorkerPreparationCodec.write(next));
    if (mapper.writeClock(updated)!=1) throw conflict("DEBUG_SCOPE_BINDING_CHANGED");
  }
  private static <T> T read(String text,Class<T> type) {
    return WorkerPreparationCodec.read(text.getBytes(StandardCharsets.UTF_8),type);
  }
  static RunStartException conflict(String code) { return new RunStartException(code,409); }
}
