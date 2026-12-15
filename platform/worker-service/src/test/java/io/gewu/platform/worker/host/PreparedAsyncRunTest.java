package io.gewu.platform.worker.host;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.StrictAsyncWork.*;
import io.gewu.platform.sdk.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class PreparedAsyncRunTest {
  private static final String DIGEST = SampleRound.hash("");
  private static final Identity NODE = new Identity("lookup");
  private static final Identity RESOURCE = StrictAsyncPlan.PROVIDER;
  private static final EventContract.KeySemantics KEYS =
      new EventContract.KeySemantics("device",List.of("entityKey"),new Identity("device-key"));
  private static final EventContract EVENT = new EventContract(new Identity("reading"),Set.of("measurement"),Map.of(),
      KEYS,new EventContract.TimeSemantics(EventContract.TimeDomain.EVENT_TIME,"eventTime",1,Map.of()),
      new EventContract.ChangeSemantics(Set.of(EventContract.ChangeMode.APPEND),List.of(),false),Set.of("GOOD"));
  private final long observed = System.currentTimeMillis();
  private final String unit = InitialUnitPreparation.Unit.keyedUnitId("scope","lookup","devices",SampleState.key("devices",new TextValue("D1")));
  private final Target target = new Target("cmd","session","run",DIGEST,DIGEST,"lookup",unit,"branch",1);
  private final InitialUnitPreparation.Layout layout = mock(InitialUnitPreparation.Layout.class);

  @Test void asyncReadPermissionExpiresWithItsAttemptAndCannotSwitchDeviceOrThread() throws Exception {
    var count = new java.util.concurrent.atomic.AtomicInteger();
    var retained = new java.util.concurrent.atomic.AtomicReference<AsyncWorkContext>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/",exchange -> {
      try (exchange) {
        count.incrementAndGet();
        var bytes = "{\"area\":\"A\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(200,bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    PackageAsyncExecutor executor = (p,ctx) -> {
      retained.set(ctx);
      assertThrows(IllegalStateException.class,() -> ctx.read(RESOURCE,new ObjectValue(Map.of("dimensionRevision",
          new TextValue("v1"),"deviceId",new TextValue("D2")))));
      CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class,() -> ctx.read(RESOURCE,p))).get();
      var value = ctx.read(RESOURCE,p);
      assertThrows(IllegalStateException.class,() -> ctx.read(RESOURCE,p));
      return value;
    };
    var host = new DeviceAreaProvider("http://127.0.0.1:"+server.getAddress().getPort(),null);
    try (var run = runner(host,executor)) {
      var frame = run.start(work(1),layout);
      var attempt = new Attempt(target,frame,1,"one",1,observed+15_000);
      assertEquals("SUCCESS",run.execute(attempt,layout).status());
      var original = new io.gewu.platform.json.PublicValueJsonCodec().decodeTagged(frame.parameters());
      assertThrows(IllegalStateException.class,() -> retained.get().read(RESOURCE,original));
      assertEquals(1,count.get());
    } finally { server.stop(0); }
  }

  @Test void independentlyRebuiltOperatorFinishesPersistedFrameAndInputWaitsDuringHttpRead() throws Exception {
    var received = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    var serviceThreads = Executors.newFixedThreadPool(2);
    server.setExecutor(serviceThreads);
    server.createContext("/areas/v1/D2",exchange -> {
      try {
        byte[] bytes = "{\"area\":\"A\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(200,bytes.length);
        exchange.getResponseBody().write(bytes);
      } finally { exchange.close(); }
    });
    server.createContext("/areas/v1/D1", exchange -> {
      received.countDown();
      try {
        if (!release.await(8,TimeUnit.SECONDS)) throw new AssertionError("provider was never released");
        byte[] bytes = "{\"area\":\"A\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(200,bytes.length);
        exchange.getResponseBody().write(bytes);
      } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
      finally { exchange.close(); }
    });
    server.start();
    var host = new DeviceAreaProvider("http://127.0.0.1:"+server.getAddress().getPort(),null);
    var threads = Executors.newSingleThreadExecutor();
    try (var original = runner(host); var rebuilt = runner(host)) {
      var start = work(1);
      var frame = original.start(start,layout);
      var timer = frame.timerChanges().get(0).timer();
      assertThrows(IllegalArgumentException.class,() -> new TimerWork(target,frame,timer,3999,3,DIGEST,Map.of()));
      assertThrows(IllegalArgumentException.class,() -> new TimerWork(target,frame,
          new ExecutionRound.Timer(NODE,new Identity("other"),1,1,timer.dueTime(),null),4000,3,DIGEST,Map.of()));
      var timerWork = new TimerWork(target,frame,timer,4000,3,DIGEST,Map.of());
      assertThrows(IllegalStateException.class,() -> original.timer(timerWork,layout));
      assertEquals(frame,original.start(start,layout));
      assertThrows(IllegalStateException.class,() -> original.start(work(2),layout));
      var recovered = WorkerPreparationCodec.read(WorkerPreparationCodec.write(frame).getBytes(StandardCharsets.UTF_8),StartFrame.class);
      var replacement = WorkerPreparationCodec.write(frame).replace("\"planPayloadDigest\":\"" + DIGEST,
          "\"planPayloadDigest\":\"" + SampleRound.hash("other plan"));
      var changed = WorkerPreparationCodec.read(replacement.getBytes(StandardCharsets.UTF_8),StartFrame.class);
      var wrongPlan = new Attempt(target,changed,frame.stateSeq(),"attempt-1",1,observed+15_000);
      assertThrows(IllegalArgumentException.class,() -> rebuilt.execute(wrongPlan,layout));
      var attempt = new Attempt(target,recovered,frame.stateSeq(),"attempt-1",1,observed+15_000);
      var future = threads.submit(() -> rebuilt.execute(attempt,layout));
      assertTrue(received.await(5,TimeUnit.SECONDS));
      assertThrows(IllegalStateException.class,() -> rebuilt.start(work(2),layout));
      String otherUnit = InitialUnitPreparation.Unit.keyedUnitId("scope","lookup","devices",SampleState.key("devices",new TextValue("D2")));
      var otherTarget = new Target("cmd","session","run",DIGEST,DIGEST,"lookup",otherUnit,"branch",1);
      var otherInput = new AppendEventJsonCodec().encode(new EventRecord(new Identity("input-D2"),measurement("D2"),Map.of()));
      var other = rebuilt.start(new Start(otherTarget,"delivery-D2",1,0,DIGEST,otherInput,observed,observed+20_000,2,Map.of()),layout);
      var otherAttempt = new Attempt(otherTarget,other,1,"attempt-D2",1,observed+15_000);
      var second = rebuilt.execute(otherAttempt,layout);
      assertEquals("SUCCESS",second.status());
      assertEquals(second,rebuilt.execute(otherAttempt,layout));
      var b2 = new ResultFrame(other.digest(),2,second);
      assertEquals(3,rebuilt.complete(new Complete(otherTarget,other,second,2,b2.digest(),b2),layout).stateSeq());
      release.countDown();
      var outcome = future.get(5,TimeUnit.SECONDS);
      assertEquals("SUCCESS",outcome.status());
      var b = new ResultFrame(frame.digest(),frame.stateSeq()+1,outcome);
      var completed = rebuilt.complete(new Complete(target,recovered,outcome,b.stateSeq(),b.digest(),b),layout);
      assertEquals(1,completed.settledCursor());
      assertEquals(3,completed.stateSeq());
      assertEquals(b.digest(),completed.outcomeFrameDigest());
      assertEquals(1,completed.events().size());
      assertEquals(frame.digest(),completed.startFrameDigest());
      var fired = rebuilt.timer(new TimerWork(target,frame,timer,4000,completed.stateSeq(),completed.digest(),Map.of()),layout);
      assertEquals(4,fired.stateSeq());
      assertEquals(1,fired.events().size());
      // 同一会话恢复后收到前一个 DATA 的迟到重发，不能重新占据 Unit。
      assertThrows(IllegalStateException.class,() -> rebuilt.start(start,layout));
      assertThrows(IllegalStateException.class,() -> rebuilt.execute(attempt,layout));
      assertEquals(fired,rebuilt.timer(new TimerWork(target,frame,timer,4000,completed.stateSeq(),completed.digest(),Map.of()),layout));
      var next = new Start(target,"delivery-2",2,4,fired.digest(),work(2).event(),observed,observed+20_000,2,Map.of());
      assertEquals(5,rebuilt.start(next,layout).stateSeq());
    } finally { release.countDown(); threads.shutdownNow(); server.stop(0); serviceThreads.shutdownNow(); }
  }

  @Test
  void failedCompletionReusesProtectedResultWithoutKeepingPartialOutput() throws Exception {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var callbacks = new java.util.concurrent.atomic.AtomicInteger();
    var provider = new DeviceAreaProvider("http://127.0.0.1:1",null);
    // 注入点在本轮已经 emit、C 尚未生成之时。物理执行器计数和业务回调计数分开核对。
    try (var worker = runner(provider,(params,host) -> {
      calls.incrementAndGet();
      return new ObjectValue(Map.of("area",new TextValue("A")));
    },() -> {
      if (callbacks.incrementAndGet()==1) throw new IllegalStateException("injected-after-emit");
    })) {
      var a = worker.start(work(1),layout);
      var receipt = worker.execute(new Attempt(target,a,1,"attempt-original",1,a.deadlineMillis()),layout);
      var b = new ResultFrame(a.digest(),2,receipt);
      var work = new Complete(target,a,receipt,b.stateSeq(),b.digest(),b);

      assertEquals("injected-after-emit",assertThrows(IllegalStateException.class,
          () -> worker.complete(work,layout)).getMessage());
      var c = worker.complete(work,layout);
      assertEquals(b.digest(),c.outcomeFrameDigest());
      assertEquals(3,c.stateSeq());
      assertEquals(1,c.events().size());
      assertEquals(c,worker.complete(work,layout));
      assertEquals(2,callbacks.get());
      assertEquals(1,calls.get());
    }
  }

  @Test
  void debugReadUsesOnlyFrozenResponseAtVirtualDeadlineAndRecoversThroughRealCallback() throws Exception {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var observedClocks=new ArrayList<Long>();
    try (var worker = runner(new DeviceAreaProvider("http://127.0.0.1:1",null),(params,host) -> {
      calls.incrementAndGet();
      assertEquals(20_000,host.deadline().toEpochMilli());
      return host.read(RESOURCE,params);
    },()->{}, observedClocks::add)) {
      var a = worker.start(new Start(target,"debug-input",1,0,DIGEST,work(1).event(),0,20_000,1,
          Map.of(),List.of(),DIGEST),layout);
      assertThrows(IllegalArgumentException.class,() -> new Attempt(target,a,1,"unbound",1,20_000));
      var work = new Attempt(target,a,1,"first",1,20_000,new DebugRead(DIGEST,"release","A",1_000));
      var result = worker.execute(work,layout);
      assertEquals("SUCCESS",result.status());
      assertEquals(result,worker.execute(work,layout));
      var b = new ResultFrame(a.digest(),2,result,1_000L);
      var end=worker.complete(new Complete(target,a,result,2,b.digest(),b),layout);
      assertEquals(3,end.stateSeq());
      var fired=worker.timer(new TimerWork(target,a,a.timerChanges().get(0).timer(),6000,
          end.stateSeq(),end.digest(),end.state(),1400L),layout);
      assertEquals(4,fired.stateSeq());
      assertEquals(List.of(0L,1000L,1400L),observedClocks);
      assertEquals(1,calls.get());
    }
  }

  private Start work(int n) {
    var record = measurement("D1");
    var wire = new AppendEventJsonCodec().encode(new EventRecord(new Identity("input-"+n),record,Map.of()));
    return new Start(target,"delivery-"+n,n,2L*(n-1),DIGEST,wire,observed,observed+20_000,2,Map.of());
  }
  private static OutputRecord measurement(String key) {
    return new OutputRecord("measurement",new TextValue(key),new TimestampValue(3,0),new ObjectValue(Map.of()),
        new Quality(Set.of("GOOD"),null,List.of()),new RecordChange.Append());
  }

  private PreparedAsyncRun runner(DeviceAreaProvider provider) {
    return runner(provider,(p,ctx) -> ctx.read(RESOURCE,p));
  }

  private PreparedAsyncRun runner(DeviceAreaProvider provider,PackageAsyncExecutor exec) {
    return runner(provider,exec,() -> {});
  }

  private PreparedAsyncRun runner(DeviceAreaProvider provider,PackageAsyncExecutor exec,Runnable afterCallbackOutput) {
    return runner(provider,exec,afterCallbackOutput,unused->{});
  }

  private PreparedAsyncRun runner(DeviceAreaProvider provider,PackageAsyncExecutor exec,Runnable afterCallbackOutput,
      java.util.function.LongConsumer observeClock) {
    var command = mock(WorkerPreparation.Command.class);
    when(command.runScope()).thenReturn("scope");
    when(command.planPayloadDigest()).thenReturn(DIGEST);
    when(layout.digest()).thenReturn(DIGEST);
    var route = mock(SampleRound.Route.class,RETURNS_DEEP_STUBS);
    when(route.stage().stageId()).thenReturn(NODE);
    when(route.stage().demands().partition().keyDomain()).thenReturn(new Identity("devices"));
    when(route.input().edge().contract()).thenReturn(EVENT);
    when(route.output().edge().contract()).thenReturn(EVENT);
    when(route.input().edge().to().portId()).thenReturn(new Identity("in"));
    when(route.output().edge().from().portId()).thenReturn(new Identity("out"));
    var spec = mock(ExecutionPlan.NodeSpec.class,RETURNS_DEEP_STUBS);
    when(spec.resolved().nodeId()).thenReturn(NODE);
    when(spec.resolved().packageDigest()).thenReturn(new PackageDigest(DIGEST));
    when(spec.resolved().asyncOperation().declaration().id()).thenReturn("device-area");
    when(spec.resolved().stateDescriptors()).thenReturn(List.of());
    when(spec.resolved().requiredCapabilities()).thenReturn(Set.of("EVENT_TIME_TIMER_V1"));
    var description = new ObjectValue(Map.of("dimensionRevision",new TextValue("v1")));
    var resources = Map.of(RESOURCE,new ResourceSnapshot(RESOURCE,ResourceSnapshot.Kind.EXTERNAL_RESOURCE,
        StrictAsyncPlan.providerDigest(description),description,Set.of("read")));
    when(spec.resourceSnapshots()).thenReturn(resources);
    var context = new OperatorExecutionContext(new Identity("scope"),spec.resolved(),resources);
    class Lookup implements Operator,AsyncResultAware,TimerAware {
      public void open() {}
      public void close() {}
      public void onEvent(InputEvent input,OutputCollector output) {
        observeClock.accept(context.current().processingTime().instant().toEpochMilli());
        context.timers().register(new Identity("audit"),new TimestampValue(4,0),null);
        var params = new ObjectValue(Map.of("dimensionRevision",new TextValue("v1"),"deviceId",input.event().entityKey()));
        context.async().request("device-area",params,params);
      }
      public void onTimer(TimerEvent timer, OutputCollector output) {
        observeClock.accept(context.current().processingTime().instant().toEpochMilli());
        assertEquals("STRICT_ASYNC_ONLY_ON_EVENT",assertThrows(IllegalStateException.class,context::async).getMessage());
        output.emit("out",measurement(((TextValue)context.current().businessKey()).value()));
      }
      public void onAsyncResult(AsyncResultEvent event,OutputCollector output) {
        observeClock.accept(context.current().processingTime().instant().toEpochMilli());
        assertThrows(IllegalStateException.class,context::async);
        assertEquals(new ObjectValue(Map.of("area",new TextValue("A"))),event.result());
        output.emit("out",measurement(((TextValue)context.current().businessKey()).value()));
        afterCallbackOutput.run();
      }
    }
    var params = schema("dimensionRevision","deviceId");
    return new PreparedAsyncRun(command,spec,route,new Lookup(),context,
        new PreparedAsyncRun.Operation(params,schema("area"),params,List.of(exec,(p,ctx)->ctx.read(RESOURCE,p))),
        provider,getClass().getClassLoader(),()->{});
  }

  private static AsyncValueSchema schema(String... fields) {
    var properties = new TreeMap<String,Object>();
    for (var f : fields) properties.put(f,Map.of("type","string"));
    String schema = WorkerPreparationCodec.write(Map.of("type","object","properties",properties,
        "required",List.of(fields),"additionalProperties",false));
    return new AsyncValueSchema(schema.getBytes(StandardCharsets.UTF_8));
  }
}
