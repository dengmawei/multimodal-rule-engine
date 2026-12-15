package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.json.ConfigurationJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionPlanCodec;
import io.gewu.platform.plan.InitialUnitPreparation;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.SampleRound;
import io.gewu.platform.plan.SampleState;
import io.gewu.platform.plan.WorkerPreparation;
import io.gewu.platform.plan.WorkerPreparation.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.sdk.*;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** 正式 Worker 和真实插件的加载与关闭路径，包材料由回环夹具提供。 */
class WorkerCleanupApplicationsIT {
  private static final String WORKER_TOKEN="fixture-worker-close-control-token";
  private static final String PACKAGE_TOKEN="fixture-worker-private-material-token";
  private static final String COMMAND="/internal/worker/preparations";
  private static final Identity ORDER=id("ordered");
  private static final Identity UNORDERED=id("unordered");
  private static final String DEVICES="devices";
  private static final PublicValue.TextValue SHARED_DEVICE=new PublicValue.TextValue("D1");
  private static final NodeRequirements REQUIREMENTS=new NodeRequirements(new NodeRequirements.Partition(null,null),
      new NodeRequirements.Time(EventContract.TimeDomain.EVENT_TIME,id("event-time"),false,false),ORDER,
      NodeRequirements.AsyncMode.NONE,Set.of(EventContract.ChangeMode.APPEND),id("append"),id("default"));

  @Test @Timeout(90)
  void closeRetainsOriginalCommandUntilPluginAndOwnedFilesAreReleased(@TempDir Path root) throws Exception {
    var platform=SourcePolicy.root();
    var evidence=Files.createDirectories(platform.resolve("evidence/wp02/worker-cleanup-"+UUID.randomUUID()));
    var bytes=Files.readAllBytes(platform.resolve("package-service/target/wp03-worker-sample-package.zip"));
    var digest=PackageDigest.ofBytes(bytes);
    var workspace=Files.createDirectory(root.resolve("worker-workspace"));
    var client=HttpClient.newHttpClient();
    var bindings=new ConcurrentHashMap<String,MaterialRequest>();
    var packages=serveMaterials(bindings);
    Process worker=null;
    try {
      var connector=new Connector(id("fixture-connector"),digest);
      int workerPort=port();
      String origin="http://127.0.0.1:"+workerPort;
      worker=launchWorker(root,evidence,workspace,packages,connector,workerPort);
      awaitHttp(client,origin,worker);
      var identity=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class);
      var frozen=plan(digest,connector);
      var command=new Command("cleanup",identity.workerId(),identity.sessionId(),"space","run","scope","graph","1",
          WorkerPreparation.fingerprint("graph","1",frozen.digest().value()),frozen.digest().value(),frozen.payload(),
          List.of(new Binding("ref",digest.value(),"1","attempt")));
      registerMaterial(bindings,command,identity,bytes);
      String wire=WorkerPreparationCodec.write(command);
      String query=origin+"/internal/worker/sessions/"+identity.sessionId()+"/preparations/"+command.commandId();
      String close=origin+COMMAND+"/close";
      var ready=receipt(call(client,origin+COMMAND,wire,200));
      assertEquals(Receipt.OPERATORS_PREPARED,ready.state());

      var lifecycle=root.resolve("worker-service-tmp/sample-worker-lifecycle.txt");
      assertEquals(List.of("OPEN clean-a"),Files.readAllLines(lifecycle));
      Path directory;
      try (var members=Files.list(workspace)) { directory=members.findFirst().orElseThrow(); }
      List<String> loadedFiles=membersOf(directory);
      assertTrue(loadedFiles.stream().anyMatch(file -> file.endsWith(".jar")));
      assertTrue(loadedFiles.stream().anyMatch(file -> file.endsWith(".zip")));

      // 插件写关闭标记时遇到真实 I/O 失败。类加载器与材料的释放责任仍由原命令持有。
      var saved=Files.move(lifecycle,root.resolve("open-marker.txt"));
      Files.createDirectory(lifecycle);
      requireCloseUnknown(call(client,close,wire,503));
      var pending=receipt(call(client,query,null,200));
      assertEquals(Receipt.CLOSING,pending.state());
      assertEquals(ready.commandDigest(),pending.commandDigest());
      assertEquals(loadedFiles,membersOf(directory));
      Files.delete(lifecycle);
      Files.move(saved,lifecycle);

      // 回调成功后故意留下一个宿主私有目录成员，验证删除未完成时也不能产生 CLOSED。
      var residual=Files.writeString(directory.resolve("held-test-resource"),"resource evidence");
      requireCloseUnknown(call(client,close,wire,503));
      assertEquals(pending,receipt(call(client,query,null,200)));
      assertEquals(List.of("OPEN clean-a","CLOSE clean-a"),Files.readAllLines(lifecycle));
      assertEquals(List.of("held-test-resource"),membersOf(directory));
      assertEquals(pending,receipt(call(client,origin+COMMAND,wire,200)));

      Files.delete(residual);
      var closed=receipt(call(client,close,wire,200));
      assertEquals(Receipt.CLOSED,closed.state());
      assertEquals(ready.commandDigest(),closed.commandDigest());
      assertEquals(closed,receipt(call(client,query,null,200)));
      assertEquals(closed,receipt(call(client,origin+COMMAND,wire,200)));
      assertEquals(List.of("OPEN clean-a","CLOSE clean-a"),Files.readAllLines(lifecycle));
      assertEquals(List.of(),membersOf(workspace));
      Files.writeString(evidence.resolve("facts.json"),JsonMapper.builder().build().writeValueAsString(Map.of(
          "fixture","local-package-material","callbackFailure",pending.state(),"residualFile",pending.state(),
          "settled",closed.state(),"lifecycle",Files.readAllLines(lifecycle),"packageDigest",digest.value(),
          "workspaceEmpty",true,"sameCommand",true)));
    } finally {
      if (worker!=null) stop(worker);
      packages.stop(0);
    }
  }

  @Test @Timeout(90)
  void sameTypeNewDigestCanRunAlongsideTheOriginalWithoutReplacingItsPlan(@TempDir Path root) throws Exception {
    var platform=SourcePolicy.root();
    var evidence=Files.createDirectories(platform.resolve("evidence/wp02/worker-package-coexistence-"+UUID.randomUUID()));
    var oldBytes=Files.readAllBytes(platform.resolve("package-service/target/wp03-worker-sample-package.zip"));
    var newBytes=Files.readAllBytes(platform.resolve("package-service/target/wp08-worker-replacement-package.zip"));
    var oldDigest=PackageDigest.ofBytes(oldBytes);
    var newDigest=PackageDigest.ofBytes(newBytes);
    assertNotEquals(oldDigest,newDigest);
    String operatorType=operatorType(oldBytes);
    assertEquals("example.test.counter",operatorType);
    assertEquals(operatorType,operatorType(newBytes));
    Path workerJar=platform.resolve("worker-service/target/worker-service-0.1.0-SNAPSHOT.jar");
    String workerJarDigest=CatalogLifecycleNginxIT.hashFile(workerJar);
    var workspace=Files.createDirectory(root.resolve("worker-workspace"));
    var bindings=new ConcurrentHashMap<String,MaterialRequest>();
    var packages=serveMaterials(bindings);
    var client=HttpClient.newHttpClient();
    var connector=new Connector(id("fixture-connector"),oldDigest);
    int workerPort=port();
    String origin="http://127.0.0.1:"+workerPort;
    Process worker=null;
    try {
      worker=launchWorker(root,evidence,workspace,packages,connector,workerPort);
      awaitHttp(client,origin,worker);
      var identity=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class);
      var original=command(identity,"old",oldDigest,connector);
      registerMaterial(bindings,original,identity,oldBytes);
      var oldReady=prepare(client,origin,original);
      assertEquals(11,execute(client,origin,original,1));

      var replacement=command(identity,"new",newDigest,connector);
      registerMaterial(bindings,replacement,identity,newBytes);
      var newReady=prepare(client,origin,replacement);
      assertEquals(20,execute(client,origin,replacement,1));
      assertEquals(11,execute(client,origin,original,2));
      assertNotEquals(original.runSpecFingerprint(),replacement.runSpecFingerprint());
      assertEquals(oldReady,query(client,origin,original));
      assertEquals(newReady,query(client,origin,replacement));
      try(var artifacts=Files.walk(workspace)) {
        var digests=new HashSet<PackageDigest>();
        for(var artifact:artifacts.filter(path -> path.toString().endsWith(".zip")).toList())
          digests.add(PackageDigest.ofBytes(Files.readAllBytes(artifact)));
        assertEquals(Set.of(oldDigest,newDigest),digests);
      }

      assertEquals(Receipt.CLOSED,receipt(call(client,origin+COMMAND+"/close",WorkerPreparationCodec.write(replacement),200)).state());
      assertEquals(oldReady,query(client,origin,original));
      assertEquals(11,execute(client,origin,original,3));
      assertEquals(Receipt.CLOSED,receipt(call(client,origin+COMMAND+"/close",WorkerPreparationCodec.write(original),200)).state());
      assertTrue(membersOf(workspace).isEmpty());
      assertEquals(identity,WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class));
      assertEquals(workerJarDigest,CatalogLifecycleNginxIT.hashFile(workerJar));
      Files.writeString(evidence.resolve("facts.json"),JsonMapper.builder().build().writeValueAsString(Map.of(
          "fixture","local-package-material","workerSession",identity.sessionId(),"workerJarDigest",workerJarDigest,"oldDigest",oldDigest.value(),
          "newDigest",newDigest.value(),"oldRunSpec",original.runSpecFingerprint(),"newRunSpec",replacement.runSpecFingerprint(),
          "oldCounts",List.of(11,11,11),"newCounts",List.of(20),"workspaceEmptyAfterClose",true)));
    } finally {
      if(worker!=null) stop(worker);
      packages.stop(0);
    }
  }

  @Test @Timeout(90)
  void sameDeviceKeyInDifferentSpacesKeepsSeparateWorkerStateAndReceipts(@TempDir Path root) throws Exception {
    var platform=SourcePolicy.root();
    var evidence=Files.createDirectories(platform.resolve("evidence/wp02/worker-space-isolation-"+UUID.randomUUID()));
    var bytes=Files.readAllBytes(platform.resolve("package-service/target/wp05-device-statistics-package.zip"));
    var digest=PackageDigest.ofBytes(bytes);
    Path workerJar=platform.resolve("worker-service/target/worker-service-0.1.0-SNAPSHOT.jar");
    String jarDigest=CatalogLifecycleNginxIT.hashFile(workerJar);
    var workspace=Files.createDirectory(root.resolve("worker-workspace"));
    var bindings=new ConcurrentHashMap<String,MaterialRequest>();
    var packages=serveMaterials(bindings);
    var client=HttpClient.newHttpClient();
    var connector=new Connector(id("fixture-connector"),digest);
    var plan=statisticsPlan(digest,connector);
    int workerPort=port();
    String origin="http://127.0.0.1:"+workerPort;
    Process worker=null;
    try {
      worker=launchWorker(root,evidence,workspace,packages,connector,workerPort);
      awaitHttp(client,origin,worker);
      var identity=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class);
      var left=statisticsCommand(identity,plan,digest,"left");
      var right=statisticsCommand(identity,plan,digest,"right");
      assertEquals(left.runSpecFingerprint(),right.runSpecFingerprint());
      registerMaterial(bindings,left,identity,bytes);
      registerMaterial(bindings,right,identity,bytes);
      prepare(client,origin,left);
      var rightReady=prepare(client,origin,right);

      var a1=statisticsWork(left,1,"15",Map.of());
      var b1=statisticsWork(right,1,"7",Map.of());
      assertNotEquals(a1.unitId(),b1.unitId());
      assertEquals(a1.state().keyDigest(),b1.state().keyDigest());
      var leftFirst=statisticsResult(client,origin,a1,1,"15");
      var rightFirst=statisticsResult(client,origin,b1,1,"7");
      assertNotEquals(new AppendEventJsonCodec().decode(leftFirst.events().get(0)).eventId(),
          new AppendEventJsonCodec().decode(rightFirst.events().get(0)).eventId());

      var wrongRun=new SampleRound.Work(a1.commandId(),a1.sessionId(),b1.runId(),a1.commandDigest(),a1.layoutDigest(),
          a1.stageId(),a1.unitId(),a1.permitId(),a1.commitBranchId(),a1.ownerEpoch(),a1.sequence(),a1.deliveryId(),
          a1.eventDigest(),a1.event(),a1.observedMillis(),a1.state());
      var wrongUnit=new SampleRound.Work(a1.commandId(),a1.sessionId(),a1.runId(),a1.commandDigest(),a1.layoutDigest(),
          a1.stageId(),b1.unitId(),a1.permitId(),a1.commitBranchId(),a1.ownerEpoch(),a1.sequence(),a1.deliveryId(),
          a1.eventDigest(),a1.event(),a1.observedMillis(),a1.state());
      assertWorkerCode(client,origin,wrongRun,"WORKER_COMMAND_CONFLICT");
      assertWorkerCode(client,origin,wrongUnit,"WORKER_ROUND_TARGET_MISMATCH");
      assertEquals(leftFirst,statisticsResult(client,origin,a1,1,"15"));
      assertEquals(rightFirst,statisticsResult(client,origin,b1,1,"7"));
      statisticsResult(client,origin,statisticsWork(left,2,"12",leftFirst.state().values()),2,"15");
      var rightSecond=statisticsResult(client,origin,statisticsWork(right,2,"18",rightFirst.state().values()),2,"18");

      assertEquals(Receipt.CLOSED,receipt(call(client,origin+COMMAND+"/close",WorkerPreparationCodec.write(left),200)).state());
      assertEquals(1,membersOf(workspace).size());
      assertEquals(rightReady,query(client,origin,right));
      assertWorkerCode(client,origin,a1,"WORKER_OPERATORS_NOT_PREPARED");
      statisticsResult(client,origin,statisticsWork(right,3,"11",rightSecond.state().values()),3,"18");
      assertEquals(Receipt.CLOSED,receipt(call(client,origin+COMMAND+"/close",WorkerPreparationCodec.write(right),200)).state());
      assertTrue(membersOf(workspace).isEmpty());
      assertEquals(identity,WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class));
      assertEquals(jarDigest,CatalogLifecycleNginxIT.hashFile(workerJar));
      var lifecycle=Files.readAllLines(root.resolve("worker-service-tmp/sample-worker-lifecycle.txt"));
      assertEquals(List.of("OPEN stat","OPEN stat","EVENT stat","EVENT stat","EVENT stat","EVENT stat","CLOSE stat",
          "EVENT stat","CLOSE stat"),lifecycle);
      Files.writeString(evidence.resolve("facts.json"),JsonMapper.builder().build().writeValueAsString(Map.of(
          "workerJarDigest",jarDigest,"packageDigest",digest.value(),"workerSession",identity.sessionId(),
          "sharedRunSpec",left.runSpecFingerprint(),"sharedKey",SHARED_DEVICE.value(),"units",List.of(a1.unitId(),b1.unitId()),
          "leftCountsAndMax",List.of(List.of(1,15),List.of(2,15)),"rightCountsAndMax",List.of(List.of(1,7),List.of(2,18),List.of(3,18)),
          "rejected",List.of("WORKER_COMMAND_CONFLICT","WORKER_ROUND_TARGET_MISMATCH","WORKER_OPERATORS_NOT_PREPARED"),
          "lifecycle",lifecycle)));
    } finally {
      if(worker!=null) stop(worker);
      packages.stop(0);
    }
  }

  @Test @Timeout(120)
  void replacementWorkerStartsAfterTheConfirmedPrefixWithoutReplayingCallbacks(@TempDir Path root) throws Exception {
    var platform=SourcePolicy.root();
    var evidence=Files.createDirectories(platform.resolve("evidence/wp02/worker-passive-takeover-"+UUID.randomUUID()));
    var bytes=Files.readAllBytes(platform.resolve("package-service/target/wp05-device-statistics-package.zip"));
    var digest=PackageDigest.ofBytes(bytes);
    var connector=new Connector(id("fixture-connector"),digest);
    var plan=statisticsPlan(digest,connector);
    var bindings=new ConcurrentHashMap<String,MaterialRequest>();
    var packages=serveMaterials(bindings);
    var client=HttpClient.newHttpClient();
    var oldRoot=Files.createDirectory(root.resolve("old-worker"));
    var newRoot=Files.createDirectory(root.resolve("replacement-worker"));
    var oldWorkspace=Files.createDirectory(oldRoot.resolve("workspace"));
    var newWorkspace=Files.createDirectory(newRoot.resolve("workspace"));
    var otherDevice=new PublicValue.TextValue("D2");
    int oldPort=port(),newPort=port();
    String oldOrigin="http://127.0.0.1:"+oldPort,newOrigin="http://127.0.0.1:"+newPort;
    Process old=null,replacement=null;
    try {
      old=launchWorker(oldRoot,evidence,oldWorkspace,packages,connector,oldPort);
      awaitHttp(client,oldOrigin,old);
      var oldIdentity=workerIdentity(client,oldOrigin);
      var initial=statisticsCommand(oldIdentity,plan,digest,"passive");
      registerMaterial(bindings,initial,oldIdentity,bytes);
      prepare(client,oldOrigin,initial);

      var e1=statisticsWork(initial,1,"8",Map.of());
      var r1=statisticsResult(client,oldOrigin,e1,1,"8");
      var e2=statisticsWork(initial,2,"7",otherDevice,0,1,Map.of(),1);
      var r2=statisticsResult(client,oldOrigin,e2,1,"7");
      var e3=statisticsWork(initial,3,"15",SHARED_DEVICE,1,2,r1.state().values(),1);
      var r3=statisticsResult(client,oldOrigin,e3,2,"15");
      var e4=statisticsWork(initial,4,"12",SHARED_DEVICE,3,3,r3.state().values(),1);
      var r4=statisticsResult(client,oldOrigin,e4,3,"15");

      // 夹具仅用真实轮次回执构造前缀，为替代进程提供控制面边界的输入。
      String prefix=SampleRound.hash("fixture-passive-start");
      prefix=SampleRound.framePrefix(prefix,e1,r1);
      prefix=SampleRound.framePrefix(prefix,e2,r2);
      prefix=SampleRound.framePrefix(prefix,e3,r3);
      prefix=SampleRound.framePrefix(prefix,e4,r4);
      old.destroyForcibly();
      assertTrue(old.waitFor(10,java.util.concurrent.TimeUnit.SECONDS));
      withdrawExitedWorkspace(oldRoot,oldWorkspace);
      assertFalse(Files.exists(oldWorkspace));
      var oldLifecycle=Files.readAllLines(oldRoot.resolve("worker-service-tmp/sample-worker-lifecycle.txt"));
      assertEquals(List.of("OPEN stat","EVENT stat","EVENT stat","EVENT stat","EVENT stat"),oldLifecycle);

      replacement=launchWorker(newRoot,evidence,newWorkspace,packages,connector,newPort);
      awaitHttp(client,newOrigin,replacement);
      var newIdentity=workerIdentity(client,newOrigin);
      assertNotEquals(oldIdentity.sessionId(),newIdentity.sessionId());
      var recovered=new Command("stats-passive-replacement",newIdentity.workerId(),newIdentity.sessionId(),initial.spaceId(),
          initial.runId(),initial.runScope(),initial.graphId(),initial.graphRevision(),initial.runSpecFingerprint(),
          initial.planPayloadDigest(),initial.planPayload(),initial.bindings(),new RecoveryPoint(4,prefix));
      registerMaterial(bindings,recovered,newIdentity,bytes);
      var ready=prepare(client,newOrigin,recovered);
      assertEquals(ready,query(client,newOrigin,recovered));
      assertNotEquals(InitialUnitPreparation.Layout.from(initial).digest(),InitialUnitPreparation.Layout.from(recovered).digest());

      var lifecyclePath=newRoot.resolve("worker-service-tmp/sample-worker-lifecycle.txt");
      assertWorkerCode(client,newOrigin,e4,"WORKER_SESSION_CHANGED");
      var alreadyConfirmed=statisticsWork(recovered,4,"12",SHARED_DEVICE,3,3,r3.state().values(),2);
      assertWorkerCode(client,newOrigin,alreadyConfirmed,"WORKER_ROUND_CONFLICT");
      assertEquals(List.of("OPEN stat"),Files.readAllLines(lifecyclePath));

      var e5=statisticsWork(recovered,5,"22",SHARED_DEVICE,4,4,r4.state().values(),2);
      assertEquals(e4.unitId(),e5.unitId());
      var r5=statisticsResult(client,newOrigin,e5,4,"22");
      assertEquals(r5,statisticsResult(client,newOrigin,e5,4,"22"));
      var e6=statisticsWork(recovered,6,"11",otherDevice,2,2,r2.state().values(),2);
      assertEquals(e2.unitId(),e6.unitId());
      statisticsResult(client,newOrigin,e6,2,"11");
      assertEquals(Receipt.CLOSED,receipt(call(client,newOrigin+COMMAND+"/close",WorkerPreparationCodec.write(recovered),200)).state());
      assertTrue(membersOf(newWorkspace).isEmpty());
      var replacementLifecycle=Files.readAllLines(lifecyclePath);
      assertEquals(List.of("OPEN stat","EVENT stat","EVENT stat","CLOSE stat"),replacementLifecycle);

      var facts=new LinkedHashMap<String,Object>();
      facts.put("scope","two real Worker processes, package and control inputs supplied by fixtures");
      facts.put("packageDigest",digest.value());
      facts.put("runId",initial.runId());
      facts.put("runScope",initial.runScope());
      facts.put("sessions",List.of(oldIdentity.sessionId(),newIdentity.sessionId()));
      facts.put("oldWorkspaceUnavailable",true);
      facts.put("recoveryPoint",recovered.recoveryPoint());
      facts.put("rejected",List.of("WORKER_SESSION_CHANGED","WORKER_ROUND_CONFLICT"));
      facts.put("confirmedAndContinued",Map.of("D1",List.of(List.of(3,15),List.of(4,22)),"D2",List.of(List.of(1,7),List.of(2,11))));
      facts.put("oldLifecycle",oldLifecycle);
      facts.put("replacementLifecycle",replacementLifecycle);
      facts.put("replacementWorkspaceReleased",true);
      Files.writeString(evidence.resolve("facts.json"),JsonMapper.builder().build().writeValueAsString(facts));
    } finally {
      if(replacement!=null) stop(replacement);
      if(old!=null) stop(old);
      packages.stop(0);
    }
  }

  private static void withdrawExitedWorkspace(Path root,Path workspace) throws Exception {
    var realRoot=root.toRealPath();
    var source=workspace.toRealPath();
    assertEquals(realRoot,source.getParent());
    var target=realRoot.resolve("unavailable-workspace");
    // Windows 在进程退出后可能仍短暂占用目录句柄，只重试夹具的撤盘动作。
    long deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
    while(true) {
      try {
        Files.move(source,target);
        return;
      } catch (AccessDeniedException busy) {
        if (System.nanoTime()>=deadline) throw busy;
        Thread.sleep(100);
      }
    }
  }

  private static IdentityProof workerIdentity(HttpClient client,String origin) throws Exception {
    return WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class);
  }

  @Test @Timeout(90)
  void aLegacyPlanCannotStartAPackageWithAnUnsupportedManifestRequirement(@TempDir Path root) throws Exception {
    var platform=SourcePolicy.root();
    var evidence=Files.createDirectories(platform.resolve("evidence/wp02/worker-manifest-admission-"+UUID.randomUUID()));
    byte[] original=Files.readAllBytes(platform.resolve("package-service/target/wp03-worker-sample-package.zip"));
    byte[] bytes=B1InstallationScenario.requireCapability(original,"BUSINESS_COVERAGE_V1");
    var digest=PackageDigest.ofBytes(bytes);
    var connector=new Connector(id("fixture-connector"),digest);
    var bindings=new ConcurrentHashMap<String,MaterialRequest>();
    var packages=serveMaterials(bindings);
    var client=HttpClient.newHttpClient();
    var workspace=Files.createDirectory(root.resolve("workspace"));
    int port=port();
    String origin="http://127.0.0.1:"+port;
    Process worker=null;
    try {
      worker=launchWorker(root,evidence,workspace,packages,connector,port);
      awaitHttp(client,origin,worker);
      var identity=workerIdentity(client,origin);
      // 以历史计划的形状发送命令，缺失的部署义务只存在于服务器取回的归档。
      var command=command(identity,"legacy-capability",digest,connector);
      assertTrue(command.plan().nodes().stream().noneMatch(node ->
          node.resolved().requiredCapabilities().contains("BUSINESS_COVERAGE_V1")));
      registerMaterial(bindings,command,identity,bytes);
      var failure=JsonMapper.builder().build().readTree(call(client,origin+COMMAND,WorkerPreparationCodec.write(command),409));
      assertEquals("WORKER_PACKAGE_CAPABILITY_UNSUPPORTED",failure.path("code").asText());
      assertTrue(membersOf(workspace).isEmpty());
      assertFalse(Files.exists(root.resolve("worker-service-tmp/sample-worker-lifecycle.txt")));
      Files.writeString(evidence.resolve("facts.json"),JsonMapper.builder().build().writeValueAsString(Map.of(
          "packageDigest",digest.value(),"missingRequiredCapability","BUSINESS_COVERAGE_V1","code",failure.path("code").asText(),
          "operatorOpened",false,"workspaceReleased",true)));
    } finally {
      if (worker!=null) stop(worker);
      packages.stop(0);
    }
  }

  private static Command statisticsCommand(IdentityProof identity,ExecutionPlanCodec.Frozen plan,PackageDigest digest,String label) {
    return new Command("stats-"+label,identity.workerId(),identity.sessionId(),"space-"+label,"run-"+label,"scope-"+label,
        "same-graph","1",WorkerPreparation.fingerprint("same-graph","1",plan.digest().value()),plan.digest().value(),plan.payload(),
        List.of(new Binding("same-ref",digest.value(),"1","attempt")));
  }

  private static SampleRound.Work statisticsWork(Command command,int sequence,String value,Map<String,String> previous) {
    return statisticsWork(command,sequence,value,SHARED_DEVICE,sequence-1,sequence,previous,1);
  }

  private static SampleRound.Work statisticsWork(Command command,int sequence,String value,PublicValue.TextValue device,
      int previousPosition,long unitSequence,Map<String,String> previous,int epoch) {
    var event=new EventRecord(id("sample-"+sequence),new OutputRecord("measurement",device,
        new PublicValue.TimestampValue(sequence,0),new PublicValue.ObjectValue(Map.of(
            "value",new PublicValue.DecimalValue(new BigDecimal(value).setScale(2)))),new Quality(Set.of("ORIGINAL_VALID"),null,List.of()),
        new RecordChange.Append()),Map.of());
    var codec=new AppendEventJsonCodec();
    codec.requireContract(event,SampleRound.Route.from(command.plan()).input().edge().contract());
    String payload=codec.encode(event);
    var layout=InitialUnitPreparation.Layout.from(command);
    String key=SampleState.key(DEVICES,device);
    var unit=InitialUnitPreparation.Unit.keyed(command.runScope(),command.runId(),"stat","OPERATOR",
        command.workerId(),command.sessionId(),DEVICES,key);
    return new SampleRound.Work(command.commandId(),command.sessionId(),command.runId(),command.digest(),layout.digest(),
        unit.stageId(),unit.unitId(),"permit-"+epoch,"branch-"+epoch,epoch,sequence,"delivery-"+sequence,SampleRound.hash(payload),payload,1000,
        new SampleState.Image(DEVICES,key,previousPosition,unitSequence,previous));
  }

  private static SampleRound.Result statisticsResult(HttpClient client,String origin,SampleRound.Work work,long count,String maximum)
      throws Exception {
    var result=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/sample-round",WorkerPreparationCodec.write(work),200),
        SampleRound.Result.class);
    result.require(work);
    assertEquals(1,result.events().size());
    var codec=new AppendEventJsonCodec();
    var output=codec.decode(result.events().get(0));
    var max=new PublicValue.DecimalValue(new BigDecimal(maximum).setScale(2));
    assertEquals(codec.decode(work.event()).entityKey(),output.entityKey());
    assertEquals(new PublicValue.Int64Value(count),output.payload().values().get("count"));
    assertEquals(max,output.payload().values().get("max"));
    var plan=statisticsDescriptors(outputContractKey());
    assertEquals(new PublicValue.Int64Value(count),SampleState.decode(plan.get(0),result.state().values().get("count")));
    assertEquals(max,SampleState.decode(plan.get(1),result.state().values().get("max")));
    return result;
  }

  private static void assertWorkerCode(HttpClient client,String origin,SampleRound.Work work,String code) throws Exception {
    var reply=call(client,origin+"/internal/worker/sample-round",WorkerPreparationCodec.write(work),409);
    assertEquals(code,JsonMapper.builder().build().readTree(reply).path("code").asText());
  }

  private static Command command(IdentityProof identity,String label,PackageDigest digest,Connector connector){
    var frozen=plan(digest,connector);
    String graph="graph-"+label;
    return new Command("prepare-"+label,identity.workerId(),identity.sessionId(),"space","run-"+label,"scope-"+label,
        graph,"1",WorkerPreparation.fingerprint(graph,"1",frozen.digest().value()),frozen.digest().value(),frozen.payload(),
        List.of(new Binding("ref-"+label,digest.value(),"1","attempt")));
  }

  private static Receipt prepare(HttpClient client,String origin,Command command) throws Exception {
    String wire=WorkerPreparationCodec.write(command);
    var result=receipt(call(client,origin+COMMAND,wire,200));
    assertEquals(Receipt.OPERATORS_PREPARED,result.state());
    var units=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/initial-units",wire,200),
        InitialUnitPreparation.Ready.class);
    units.require(command,InitialUnitPreparation.Layout.from(command));
    return result;
  }

  private static Receipt query(HttpClient client,String origin,Command command) throws Exception {
    return receipt(call(client,origin+"/internal/worker/sessions/"+command.sessionId()+"/preparations/"+command.commandId(),null,200));
  }

  private static long execute(HttpClient client,String origin,Command command,int sequence) throws Exception {
    var codec=new AppendEventJsonCodec();
    var event=new EventRecord(id("reading-"+sequence),new OutputRecord("reading",new PublicValue.TextValue("device-A"),
        new PublicValue.TimestampValue(1,0),new PublicValue.ObjectValue(Map.of("count",new PublicValue.Int64Value(10))),
        Quality.unknown(),new RecordChange.Append()),Map.of());
    String payload=codec.encode(event);
    var layout=InitialUnitPreparation.Layout.from(command);
    var unit=layout.units().stream().filter(item->item.stageId().equals("clean-a")).findFirst().orElseThrow();
    var work=new SampleRound.Work(command.commandId(),command.sessionId(),command.runId(),command.digest(),layout.digest(),
        unit.stageId(),unit.unitId(),"permit","branch",1,sequence,"delivery-"+sequence,SampleRound.hash(payload),payload,1_000);
    var result=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/sample-round",WorkerPreparationCodec.write(work),200),
        SampleRound.Result.class);
    result.require(work);
    assertEquals(1,result.events().size());
    return ((PublicValue.Int64Value)codec.decode(result.events().get(0)).payload().values().get("count")).value();
  }

  private static String operatorType(byte[] bytes) throws Exception {
    try(var archive=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
      for(var entry=archive.getNextEntry();entry!=null;entry=archive.getNextEntry())
        if(entry.getName().equals("manifest.json"))
          return JsonMapper.builder().build().readTree(archive.readAllBytes()).path("operatorType").asText();
    }
    throw new IllegalArgumentException("fixture manifest missing");
  }

  private static HttpServer serveMaterials(Map<String,MaterialRequest> bindings) throws Exception {
    var packages=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    packages.createContext("/internal/package-runs/",exchange -> {
      try (exchange) {
        var expected=bindings.get(exchange.getRequestURI().getPath());
        if(expected==null || !"GET".equals(exchange.getRequestMethod())
            || !("Bearer "+PACKAGE_TOKEN).equals(exchange.getRequestHeaders().getFirst("X-Gewu-Service-Authorization"))) {
          exchange.sendResponseHeaders(403,-1);
          return;
        }
        var command=expected.command();
        var binding=command.bindings().get(0);
        var headers=exchange.getResponseHeaders();
        headers.set("Content-Type","application/octet-stream");
        headers.set("X-Gewu-Run-Id",command.runId());
        headers.set("X-Gewu-RunSpec-Fingerprint",command.runSpecFingerprint());
        headers.set("X-Gewu-Package-Digest",binding.packageDigest());
        headers.set("X-Gewu-Catalog-Generation",binding.catalogGeneration());
        headers.set("X-Gewu-Validation-Attempt",binding.validationAttemptId());
        headers.set("X-Gewu-Validated-Sdk",expected.identity().sdkDigest());
        exchange.sendResponseHeaders(200,expected.bytes().length);
        exchange.getResponseBody().write(expected.bytes());
      }
    });
    packages.start();
    return packages;
  }

  private static void registerMaterial(Map<String,MaterialRequest> bindings,Command command,IdentityProof identity,byte[] bytes) {
    String ref=command.bindings().get(0).referenceId();
    bindings.put("/internal/package-runs/spaces/"+command.spaceId()+"/references/"+ref+"/material",
        new MaterialRequest(command,identity,bytes));
  }

  private static Process launchWorker(Path root,Path evidence,Path workspace,HttpServer packages,Connector connector,int port)
      throws Exception {
    var profile=new SamplePlanAdmission.Profile(Set.of(connector),Set.of(connector),Set.of(id("event-time")),
        Set.of(ORDER,UNORDERED),Set.of(id("append")),Set.of(id("default")));
    var runtime=new Properties();
    runtime.setProperty("worker.id","fixture-worker");
    runtime.setProperty("workspace.directory",workspace.toString());
    runtime.setProperty("control.token",WORKER_TOKEN);
    runtime.setProperty("packages.origin","http://127.0.0.1:"+packages.getAddress().getPort());
    runtime.setProperty("packages.token",PACKAGE_TOKEN);
    runtime.setProperty("sample.profile-file",Files.writeString(root.resolve("profile.json"),WorkerPreparationCodec.write(profile)).toString());
    var settings=base(port);
    settings.setProperty("gewu.worker-preparation.enabled","true");
    settings.setProperty("gewu.worker-preparation.runtime-file",save(root.resolve("worker-private.properties"),runtime).toString());
    return start("worker-service",root,evidence,settings);
  }

  private static ExecutionPlanCodec.Frozen plan(PackageDigest digest,Connector connector) {
    var changes=Set.of(EventContract.ChangeMode.APPEND);
    var time=EventContract.TimeDomain.EVENT_TIME;
    var kinds=Set.of("reading");
    var contract=new EventContract(id("reading"),kinds,Map.of("count",new EventContract.Field(ValueType.Primitive.INT64,true,null,null)),
        new EventContract.KeySemantics("device",List.of("id"),id("text")),
        new EventContract.TimeSemantics(time,"time",1,Map.of()),new EventContract.ChangeSemantics(changes,List.of(),false),Set.of("UNKNOWN"));
    var requirement=new PortContract.EventRequirement(kinds,changes,time,List.of(),Set.of(),false);
    var cardinality=new PortContract.Cardinality(1,1);
    var input=new PortContract("in",PortContract.Direction.INPUT,"data",cardinality,requirement,PortContract.OutputRule.NONE,null);
    var output=new PortContract("out",PortContract.Direction.OUTPUT,"data",cardinality,requirement,PortContract.OutputRule.RESOLVED,null);
    var config=new ConfigurationJsonCodec().canonicalize("{}");
    var source=node("source",Role.SOURCE,List.of(output),Map.of("out",contract),digest,connector,config);
    var operator=node("clean-a",Role.OPERATOR,List.of(input,output),Map.of("out",contract),digest,null,config);
    var sink=node("sink",Role.SINK,List.of(input),Map.of(),digest,connector,config);
    var first=exchange("source","clean-a",contract);
    var second=exchange("clean-a","sink",contract);
    return ExecutionPlanCodec.freeze(new ExecutionPlan(id("fixture-rules"),digest,digest,digest,List.of(source,operator,sink),
        List.of(stage(source,null,first),stage(operator,first,second),stage(sink,second,null)),List.of(first,second),List.of()));
  }

  private static ExecutionPlanCodec.Frozen statisticsPlan(PackageDigest digest,Connector connector) {
    var kinds=Set.of("measurement");
    var changes=Set.of(EventContract.ChangeMode.APPEND);
    var time=EventContract.TimeDomain.EVENT_TIME;
    var key=outputContractKey();
    var clock=new EventContract.TimeSemantics(time,"eventTime",1,Map.of());
    var change=new EventContract.ChangeSemantics(changes,List.of(),true);
    var quality=Set.of("ORIGINAL_VALID");
    var decimal=new ValueType.DecimalType(18,2);
    var inputContract=new EventContract(id("temperature"),kinds,
        Map.of("value",new EventContract.Field(decimal,true,"Cel",null)),key,clock,change,quality);
    var outputContract=new EventContract(id("device-statistics"),kinds,Map.of(
        "count",new EventContract.Field(ValueType.Primitive.INT64,true,null,null),
        "max",new EventContract.Field(decimal,true,"Cel",null),
        "trigger",new EventContract.Field(ValueType.Primitive.STRING,true,null,null)),key,clock,change,quality);
    var requirement=new PortContract.EventRequirement(kinds,changes,time,List.of(),quality,true);
    var cardinality=new PortContract.Cardinality(1,1);
    var in=new PortContract("in",PortContract.Direction.INPUT,"measurement",cardinality,requirement,PortContract.OutputRule.NONE,null);
    var out=new PortContract("out",PortContract.Direction.OUTPUT,"measurement",cardinality,requirement,PortContract.OutputRule.RESOLVED,null);
    var config=new ConfigurationJsonCodec().canonicalize("{}");
    var source=node("source",Role.SOURCE,List.of(out),Map.of("out",inputContract),digest,connector,config);
    var unorderedSink=new NodeRequirements(REQUIREMENTS.partition(),REQUIREMENTS.time(),UNORDERED,REQUIREMENTS.asyncMode(),changes,
        REQUIREMENTS.publicationProfile(),REQUIREMENTS.resourceClass());
    var sink=node("sink",Role.SINK,List.of(in),Map.of(),digest,connector,config,unorderedSink);
    var partition=new NodeRequirements.Partition(id(DEVICES),key);
    var requirements=new NodeRequirements(partition,REQUIREMENTS.time(),ORDER,REQUIREMENTS.asyncMode(),changes,
        REQUIREMENTS.publicationProfile(),REQUIREMENTS.resourceClass());
    var operator=new NodeSpec(new ResolvedNode(id("stat"),"example.test.counter",digest,new ConfigView(config.value()),
        config.fingerprint(),new PortShape(List.of(in,out)),Map.of("out",outputContract),statisticsDescriptors(key),
        requirements,Map.of(),Set.of(),List.of()),new Revision("1"),id("attempt"),Role.OPERATOR,null,digest);
    var firstEdge=new EdgeSpec(id("source-out"),new PortRef(id("source"),id("out")),new PortRef(id("stat"),id("in")),inputContract);
    var secondEdge=new EdgeSpec(id("stat-out"),new PortRef(id("stat"),id("out")),new PortRef(id("sink"),id("in")),outputContract);
    var first=new ExchangeSpec(id("source-exchange"),firstEdge,id("source"),id("stat"),id("out"),id("in"),Mode.KEY_BY,partition,ORDER);
    var second=new ExchangeSpec(id("stat-exchange"),secondEdge,id("stat"),id("sink"),id("out"),id("in"),Mode.REBALANCE,
        REQUIREMENTS.partition(),UNORDERED);
    return ExecutionPlanCodec.freeze(new ExecutionPlan(id("fixture-rules"),digest,digest,digest,List.of(source,operator,sink),
        List.of(stage(source,null,first),stage(operator,first,second),stage(sink,second,null)),List.of(first,second),List.of()));
  }

  private static EventContract.KeySemantics outputContractKey() {
    return new EventContract.KeySemantics("device",List.of("entityKey"),id("device-key"));
  }

  private static List<StateDescriptor> statisticsDescriptors(EventContract.KeySemantics key) {
    return List.of(statisticsDescriptor("count",ValueType.Primitive.INT64,key),
        statisticsDescriptor("max",new ValueType.DecimalType(18,2),key));
  }

  private static StateDescriptor statisticsDescriptor(String name,ValueType type,EventContract.KeySemantics key) {
    return new StateDescriptor(id("stat"),name,StateDescriptor.Kind.VALUE,key,type,null,null,SampleState.CODEC_ID,
        new Revision("1"),StateDescriptor.CleanupPolicy.retained(),new StateDescriptor.ResourceLimit(64,1));
  }

  private static NodeSpec node(String name,Role role,List<PortContract> ports,Map<String,EventContract> outputs,
      PackageDigest digest,Connector connector,ConfigurationJsonCodec.Document config) {
    return node(name,role,ports,outputs,digest,connector,config,REQUIREMENTS);
  }

  private static NodeSpec node(String name,Role role,List<PortContract> ports,Map<String,EventContract> outputs,
      PackageDigest digest,Connector connector,ConfigurationJsonCodec.Document config,NodeRequirements requirements) {
    return new NodeSpec(new ResolvedNode(id(name),"example.test.counter",digest,new ConfigView(config.value()),config.fingerprint(),
        new PortShape(ports),outputs,List.of(),requirements,Map.of(),Set.of(),List.of()),new Revision("1"),id("attempt"),
        role,connector,digest);
  }

  private static StageSpec stage(NodeSpec node,ExchangeSpec input,ExchangeSpec output) {
    var name=node.resolved().nodeId();
    return new StageSpec(name,List.of(name),node.role(),node.resolved().requirements(),
        input==null ? List.of() : List.of(new PortMapping(input.inputStagePort(),input.edge().to(),input.edge().edgeId())),
        output==null ? List.of() : List.of(new PortMapping(output.outputStagePort(),output.edge().from(),output.edge().edgeId())),List.of());
  }

  private static ExchangeSpec exchange(String from,String to,EventContract contract) {
    var edge=new EdgeSpec(id(from+"-out"),new PortRef(id(from),id("out")),new PortRef(id(to),id("in")),contract);
    return new ExchangeSpec(id(from+"-exchange"),edge,id(from),id(to),id("out"),id("in"),Mode.FORWARD,REQUIREMENTS.partition(),ORDER);
  }

  private static Identity id(String value) { return new Identity(value); }

  private static List<String> membersOf(Path directory) throws Exception {
    try (var members=Files.list(directory)) { return members.map(path -> path.getFileName().toString()).sorted().toList(); }
  }

  private static byte[] call(HttpClient client,String address,String body,int status) throws Exception {
    var result=request(client,address,body);
    assertEquals(status,result.statusCode(),() -> new String(result.body(),java.nio.charset.StandardCharsets.UTF_8));
    return result.body();
  }

  private static HttpResponse<byte[]> request(HttpClient client,String address,String body) throws Exception {
    var request=HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(10))
        .header("X-Gewu-Worker-Control-Authorization","Bearer "+WORKER_TOKEN).header("Content-Type","application/json");
    return client.send((body==null ? request.GET() : request.POST(HttpRequest.BodyPublishers.ofString(body))).build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }

  private static Receipt receipt(byte[] bytes) { return WorkerPreparationCodec.read(bytes,Receipt.class); }

  private static void requireCloseUnknown(byte[] bytes) {
    assertEquals("WORKER_PREPARATION_RESULT_UNKNOWN",JsonMapper.builder().build().readTree(bytes).path("code").asText());
  }

  @Test @Timeout(90)
  void leakedPluginThreadKeepsItsConnectionAndPackageOwnedUntilRetry(@TempDir Path root) throws Exception {
    var platform=SourcePolicy.root();
    var evidence=Files.createDirectories(platform.resolve("evidence/wp02/worker-resource-leak-"+UUID.randomUUID()));
    var bytes=Files.readAllBytes(platform.resolve("package-service/target/wp08-worker-resource-leak-package.zip"));
    var digest=PackageDigest.ofBytes(bytes);
    var workerJar=platform.resolve("worker-service/target/worker-service-0.1.0-SNAPSHOT.jar");
    String jarDigest=CatalogLifecycleNginxIT.hashFile(workerJar);
    var workspace=Files.createDirectory(root.resolve("worker-workspace"));
    var materials=new ConcurrentHashMap<String,MaterialRequest>();
    var packages=serveMaterials(materials);
    var client=HttpClient.newHttpClient();
    var connector=new Connector(id("fixture-connector"),digest);
    int workerPort=port();
    String origin="http://127.0.0.1:"+workerPort;
    Process worker=null;
    try (var loopback=new ServerSocket()) {
      loopback.bind(new InetSocketAddress("127.0.0.1",0));
      loopback.setSoTimeout(10_000);
      var workerTmp=Files.createDirectory(root.resolve("worker-service-tmp"));
      Files.writeString(workerTmp.resolve("fixture-leak-port"),Integer.toString(loopback.getLocalPort()));
      worker=launchWorker(root,evidence,workspace,packages,connector,workerPort);
      awaitHttp(client,origin,worker);
      var identity=WorkerPreparationCodec.read(call(client,origin+"/internal/worker/identity",null,200),IdentityProof.class);
      var command=command(identity,"leak",digest,connector);
      registerMaterial(materials,command,identity,bytes);
      var ready=prepare(client,origin,command);
      try(var connection=loopback.accept()) {
        connection.setSoTimeout(5000);
        assertEquals(1,connection.getInputStream().read());
        var neighborBytes=Files.readAllBytes(platform.resolve("package-service/target/wp03-worker-sample-package.zip"));
        var neighbor=command(identity,"neighbor",PackageDigest.ofBytes(neighborBytes),connector);
        registerMaterial(materials,neighbor,identity,neighborBytes);
        prepare(client,origin,neighbor);
        String close=origin+COMMAND+"/close";
        String wire=WorkerPreparationCodec.write(command);
        var error=JsonMapper.builder().build().readTree(call(client,close,wire,503));
        assertEquals("WORKER_PLUGIN_THREADS_ACTIVE",error.path("code").asText());
        var pending=query(client,origin,command);
        assertEquals(Receipt.CLOSING,pending.state());
        assertEquals(ready.commandDigest(),pending.commandDigest());
        assertEquals(pending,receipt(call(client,origin+COMMAND,wire,200)));
        assertEquals(Receipt.CLOSED,receipt(call(client,close,WorkerPreparationCodec.write(neighbor),200)).state());
        var callback=workerTmp.resolve("fixture-plugin-close.txt");
        assertEquals(List.of("CLOSE"),Files.readAllLines(callback));
        var retained=new ArrayList<String>();
        try(var files=Files.walk(workspace)) {
          for(var file:files.filter(Files::isRegularFile).toList()) retained.add(file.getFileName().toString());
        }
        assertTrue(retained.stream().anyMatch(file->file.endsWith(".zip")));
        assertTrue(retained.stream().anyMatch(file->file.endsWith(".jar")));

        connection.getOutputStream().write(2);
        assertEquals(-1,connection.getInputStream().read(),"plugin closed the real loopback connection");
        var closed=retryCloseAfterThreadExit(client,close,wire);
        assertEquals(Receipt.CLOSED,closed.state());
        assertEquals(ready.commandDigest(),closed.commandDigest());
        assertEquals(closed,query(client,origin,command));
        assertEquals(List.of("CLOSE"),Files.readAllLines(callback));
        assertTrue(membersOf(workspace).isEmpty());
        assertEquals(jarDigest,CatalogLifecycleNginxIT.hashFile(workerJar));
        Files.writeString(evidence.resolve("facts.json"),JsonMapper.builder().build().writeValueAsString(Map.of(
            "workerJarDigest",jarDigest,"packageDigest",digest.value(),"pending",pending.state(),
            "reason",error.path("code").asText(),"closeCallbacks",1,"loopbackPeerObservedEof",true,
            "settled",closed.state(),"originalCommand",closed.commandDigest(),"workspaceEmpty",true,"neighborClosed",true)));
      }
    } finally {
      if(worker!=null) stop(worker);
      packages.stop(0);
    }
  }

  private static Receipt retryCloseAfterThreadExit(HttpClient client,String close,String wire) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
    while (true) {
      var response=request(client,close,wire);
      if(response.statusCode()==200) return receipt(response.body());
      assertEquals(503,response.statusCode());
      assertTrue(System.nanoTime()<deadline,"plugin thread did not exit before retry deadline");
      Thread.sleep(25);
    }
  }

  private record MaterialRequest(Command command,IdentityProof identity,byte[] bytes) {}
}
