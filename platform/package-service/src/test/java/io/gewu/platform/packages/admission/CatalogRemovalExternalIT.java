package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.lifecycle.application.*;
import io.gewu.platform.packages.preview.domain.*;
import io.gewu.platform.packages.preview.persistence.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;

/** 仅删除本类通过正式安装链路创建的精确对象；历史测试对象不在清理范围内。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS) @Timeout(120)
class CatalogRemovalExternalIT {
  @TempDir Path temp;
  final Scope scope=new Scope("t08-removal-test", "org-"+id());
  final AuditActor actor=new AuditActor("removal-admin","removal-workbench");
  ExternalEnvironment env; InstallationMapper installations; InstallationStore catalog;
  PackageRemovalMapper removals; MyBatisPackageRemovalStore store; MyBatisPreviewGrantStore grants;
  final List<Map<String,String>> evidence=new ArrayList<>();
  @BeforeAll void prepare() throws Exception {
    env=new ExternalEnvironment(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try(var connection=env.ds.getConnection()) {
      var runner=new ScriptRunner(connection);runner.setLogWriter(null);runner.setErrorLogWriter(null);runner.setStopOnError(true);
      for(String file:List.of("V010__wp01_t06_preview.sql","V011__wp01_t06_preview_gate.sql","V012__wp01_t08_catalog_action.sql","V013__package_validation_inventory.sql","V014__package_removal.sql"))
        try(var input=new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/db/migration/"+file)),StandardCharsets.UTF_8)){runner.runScript(input);}
    }
    var sessions=new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    installations=sessions.getMapper(InstallationMapper.class);
    catalog=new MyBatisInstallationStore(installations,env.mapper,env.tx);
    removals=sessions.getMapper(PackageRemovalMapper.class);
    grants=new MyBatisPreviewGrantStore(sessions.getMapper(PreviewGrantMapper.class),installations,env.mapper,env.tx);
    store=new MyBatisPackageRemovalStore(removals,installations,env.mapper,env.tx);
  }
  @AfterAll void close() throws Exception {
    try{Files.writeString(Path.of("target/t08-removal-facts.json"),tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(evidence));}
    finally{if(env!=null)env.close();}
  }
  Installation install() throws Exception {return T08InstalledFixture.install(env,catalog,scope,actor,temp);}
  PackageRemovalCoordinator coordinator(ObjectStore objects){return new PackageRemovalCoordinator(store,grants,objects);}
  io.gewu.platform.packages.lifecycle.domain.PackageRemoval accept(Installation row,String request) {
    var result=store.accept(scope,actor,request,new PackageDigest(row.digest()),row.catalogGeneration(),"本轮精确资源清理");
    var material=env.store.get(scope,row.sourceOperationId());
    evidence.add(Map.of("operationId",result.operationId(),"sourceOperationId",material.operationId(),"objectKey",material.objectKey(),"version",Objects.toString(material.versionId(),"")));
    return result;
  }
  @Test void exactRemovalRetainsReportIndexAndTombstoneAndRejectsNewBinding() throws Exception {
    var row=install();var report=catalog.attempt(scope,row.operationId(),row.attemptId());
    var inventory=catalog.attemptInventory(scope,row.operationId(),row.attemptId());String request=id();
    var accepted=accept(row,request);assertEquals("DRAINING",accepted.status());
    assertEquals(accepted,store.accept(scope,actor,request,new PackageDigest(row.digest()),row.catalogGeneration(),"本轮精确资源清理"));
    var removed=coordinator(env.objects).advance(scope,accepted.operationId());
    assertEquals("REMOVED",removed.status());assertEquals(PackageState.REMOVED,catalog.get(scope,row.operationId()).state());
    assertEquals(report,catalog.attempt(scope,row.operationId(),row.attemptId()));
    assertEquals(inventory,catalog.attemptInventory(scope,row.operationId(),row.attemptId()));
    assertTrue(env.store.activeUses(scope,row.sourceOperationId()).isEmpty());
    var material=env.store.get(scope,row.sourceOperationId());assertEquals(Admission.CLEANED,material.phase());
    assertThrows(ObjectStore.Missing.class,()->env.objects.open(material.objectKey(),material.versionId()));
    assertEquals(removed,coordinator(env.objects).advance(scope,accepted.operationId()));
    assertEquals(removed,store.byRequest(scope,actor,request));
    error("REQUEST_CONFLICT",()->store.accept(scope,actor,request,new PackageDigest(row.digest()),row.catalogGeneration(),"改写请求"));
  }
  @Test void openReadBlocksDeletionAndNewUsesAreFencedWithoutPretendingRelease() throws Exception {
    var row=install();String token=PackageDigest.ofBytes(new byte[]{4}).value();
    var page=grants.open(scope,actor,new PreviewGrantStore.Open(id(),id(),id(),id(),row.digest(),row.catalogGeneration()),token,false,System.currentTimeMillis()+60000,System.currentTimeMillis());
    var owner=new PreviewRead.Owner(PackageDigest.ofBytes(new byte[]{5}).value(),ProcessHandle.current().pid(),ProcessHandle.current().info().startInstant().orElseThrow().toString());
    var read=grants.beginRead(scope,page.grantId(),id(),token,owner,System.currentTimeMillis());
    var material=env.store.get(scope,row.sourceOperationId());
    try(var bytes=env.objects.open(material.objectKey(),material.versionId())) {
      var accepted=accept(row,id());assertEquals("REVOKED",grants.get(scope,page.grantId()).state());
      assertEquals("DRAINING",coordinator(env.objects).advance(scope,accepted.operationId()).status());
      assertEquals("READING",grants.read(scope,page.grantId(),read.readId()).state());assertTrue(bytes.stream().read()>=0);
      assertThrows(AdmissionException.class,()->env.store.acquire(scope,row.sourceOperationId(),id(),id(),"TEST",actor));
      assertThrows(AdmissionException.class,()->grants.beginRead(scope,page.grantId(),id(),token,owner,System.currentTimeMillis()));
      bytes.close();grants.endRead(scope,page.grantId(),read.readId(),owner);
      assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
      assertEquals("RELEASED",grants.get(scope,page.grantId()).state());
    }
  }
  @Test void auditFailureCannotCloseGateAndDeleteResponseLossIsReconciledAfterRestart() throws Exception {
    var row=install();var broken=spy(env.mapper);doThrow(new IllegalStateException("audit unavailable")).when(broken).audit(any());String request=id();
    var failing=new MyBatisPackageRemovalStore(removals,installations,broken,env.tx);
    assertThrows(IllegalStateException.class,()->failing.accept(scope,actor,request,new PackageDigest(row.digest()),row.catalogGeneration(),"审计故障"));
    assertNull(store.byRequest(scope,actor,request));assertEquals(PackageState.AVAILABLE,catalog.get(scope,row.operationId()).state());
    var accepted=accept(row,request);var lost=spy(env.objects);
    doAnswer(call->{call.callRealMethod();throw new IOException("delete acknowledgement lost");}).when(lost).delete(anyString(),nullable(String.class));
    assertThrows(IOException.class,()->coordinator(lost).advance(scope,accepted.operationId()));
    assertEquals("DELETING",store.get(scope,accepted.operationId()).status());
    store=new MyBatisPackageRemovalStore(removals,installations,env.mapper,env.tx);
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
  }
  @Test void concurrentRequestsSerializeAndUnknownAcceptanceQueriesOriginalOperation() throws Exception {
    var row=install();String request=id();var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Callable<io.gewu.platform.packages.lifecycle.domain.PackageRemoval> call=()->store.accept(scope,actor,request,new PackageDigest(row.digest()),row.catalogGeneration(),"并发移除");
      var a=pool.submit(call);var b=pool.submit(call);var accepted=a.get(20,java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(accepted,b.get(20,java.util.concurrent.TimeUnit.SECONDS));
      error("REMOVAL_ALREADY_REQUESTED",()->accept(row,id()));
      error("REMOVAL_HOLDER_MISMATCH",()->store.byRequest(scope,new AuditActor(actor.actorId(),"another-service"),request));
      assertNull(store.byRequest(new Scope(scope.tenantId(),"other-org"),actor,request));
      assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
    } finally {pool.shutdownNow();}
    var second=install();String original=id();
    var lost=spy(store);doAnswer(call->{call.callRealMethod();throw new IllegalStateException("reply lost after durable commit");})
        .when(lost).accept(any(),any(),anyString(),any(),anyLong(),anyString());
    assertThrows(IllegalStateException.class,()->lost.accept(scope,actor,original,new PackageDigest(second.digest()),second.catalogGeneration(),"结果未知"));
    var receipt=store.byRequest(scope,actor,original);assertNotNull(receipt);
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,receipt.operationId()).status());
  }
  @Test void otherReferencesAndPostDeleteAuditFailureKeepResponsibility() throws Exception {
    var row=install();String use=id();env.store.acquire(scope,row.sourceOperationId(),use,"future-run","RUN",actor);
    var accepted=accept(row,id());assertEquals("MATERIAL_REFERENCES_PENDING",coordinator(env.objects).advance(scope,accepted.operationId()).lastError());
    assertFalse(env.store.materialUse(scope,row.sourceOperationId(),use).released());
    env.store.release(scope,row.sourceOperationId(),use,actor);
    var audited=spy(env.mapper);doThrow(new IllegalStateException("audit unavailable")).when(audited).audit(argThat(e->e.eventType().equals("PACKAGE_REMOVED")));
    var failingStore=new MyBatisPackageRemovalStore(removals,installations,audited,env.tx);
    assertThrows(IllegalStateException.class,()->new PackageRemovalCoordinator(failingStore,grants,env.objects).advance(scope,accepted.operationId()));
    assertEquals(PackageState.REMOVING,catalog.get(scope,row.operationId()).state());assertEquals("DELETING",store.get(scope,accepted.operationId()).status());
    assertEquals(Admission.CLEANING,env.store.get(scope,row.sourceOperationId()).phase());
    error("PACKAGE_REMOVAL_REQUESTED",()->env.store.cleaning(scope,row.sourceOperationId(),actor));
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
  }
  @Test void transientObjectErrorIsNotMissingAndIgnoredDeleteIsNotCompleted() throws Exception {
    var row=install();var accepted=accept(row,id());var offline=spy(env.objects);
    doThrow(new IOException("temporary network fault")).when(offline).open(anyString(),nullable(String.class));
    assertThrows(IOException.class,()->coordinator(offline).advance(scope,accepted.operationId()));verify(offline,never()).delete(any(),any());
    assertEquals("DELETING",store.get(scope,accepted.operationId()).status());
    var ignored=spy(env.objects);doNothing().when(ignored).delete(anyString(),nullable(String.class));
    assertEquals("OBJECT_DELETE_NOT_CONFIRMED",assertThrows(IOException.class,()->coordinator(ignored).advance(scope,accepted.operationId())).getMessage());
    assertEquals("DELETING",store.get(scope,accepted.operationId()).status());
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
  }
  @Test void removalAfterRevalidationKeepsBothAttemptsAndOriginalCatalogOwner() throws Exception {
    var first=install();var old=catalog.attempt(scope,first.operationId(),first.attemptId());var oldIndex=catalog.attemptInventory(scope,first.operationId(),first.attemptId());
    var admin=new AuditActor("second-reviewer",actor.serviceActor());
    var sessions=new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    new MyBatisCatalogLifecycleStore(sessions.getMapper(CatalogLifecycleMapper.class),installations,env.mapper,env.tx)
        .disable(scope,admin,id(),new PackageDigest(first.digest()),first.catalogGeneration(),"再次审核");
    var disabled=catalog.get(scope,first.operationId());
    try(var runner=new io.gewu.platform.packages.installation.application.InstallationCoordinator(catalog,env.store,env.objects,
        new io.gewu.platform.packages.installation.host.HostWorkspace(Files.createDirectory(temp.resolve(id())),"remove-revalidation-host","remove-workspace"),
        io.gewu.platform.packages.validation.ValidationProfile.defaults().withEntryBytes(16L<<20),(scope.spaceId()+" "+first.digest()).getBytes(StandardCharsets.UTF_8),
        new io.gewu.platform.verifier.ProcessSupervisor(),"removal-verifier",java.time.Duration.ofSeconds(10),2)) {
      catalog.revalidate(scope,admin,id(),first.operationId(),first.attemptId(),disabled.catalogGeneration(),runner.binding(),"不同管理员重验");
      error("VALIDATION_OPERATION_ACTIVE",()->store.accept(scope,actor,id(),new PackageDigest(first.digest()),catalog.get(scope,first.operationId()).catalogGeneration(),"验证尚未完成"));
      long end=System.nanoTime()+java.time.Duration.ofSeconds(40).toNanos();boolean done=false;
      while(System.nanoTime()<end){if(runner.advance(scope,first.operationId()).resourcesReleased()){done=true;break;}Thread.sleep(25);}
      assertTrue(done);
    }
    var latest=catalog.get(scope,first.operationId());var latestIndex=catalog.attemptInventory(scope,first.operationId(),latest.attemptId());
    var accepted=accept(latest,id());
    assertThrows(AdmissionException.class,()->catalog.revalidate(scope,admin,id(),latest.operationId(),latest.attemptId(),accepted.acceptedGeneration(),latest.binding(),"移除期间重验"));
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
    assertEquals(old,catalog.attempt(scope,first.operationId(),first.attemptId()));assertEquals(oldIndex,catalog.attemptInventory(scope,first.operationId(),first.attemptId()));
    assertEquals(latestIndex,catalog.attemptInventory(scope,first.operationId(),latest.attemptId()));
    assertEquals(2,catalog.attempts(scope,first.operationId(),null,10).size());
    assertTrue(env.store.materialUse(scope,first.sourceOperationId(),first.catalogUseId()).released());
    assertEquals(actor.actorId(),env.store.materialUse(scope,first.sourceOperationId(),first.catalogUseId()).actorId());
  }
  @Test void removalAcceptedAfterPublishWaitsForActualVerifierCleanup() throws Exception {
    var observed=spy(catalog);var accepted=new java.util.concurrent.atomic.AtomicReference<io.gewu.platform.packages.lifecycle.domain.PackageRemoval>();
    doAnswer(call->{
      Installation published=(Installation)call.callRealMethod();var receipt=accept(published,id());accepted.set(receipt);
      assertEquals("VALIDATION_RESOURCES_PENDING",coordinator(env.objects).advance(scope,receipt.operationId()).lastError());
      assertFalse(catalog.attempt(scope,published.operationId(),published.attemptId()).resourcesReleased());
      return catalog.get(scope,published.operationId());
    }).when(observed).publish(any(),any(),any());
    var row=T08InstalledFixture.install(env,observed,scope,actor,temp,PackageState.DISABLED);
    assertTrue(catalog.attempt(scope,row.operationId(),row.attemptId()).resourcesReleased());
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.get().operationId()).status());
  }
  @Test void realCoordinatorProcessDeathAfterDeletionResumesOriginalResponsibility() throws Exception {
    var row=install();var accepted=accept(row,id());Path marker=temp.resolve(id()+".receipt");
    var builder=new ProcessBuilder(io.gewu.platform.verifier.RuntimeLayout.currentExplodedOrPlainJars().javaExecutable().toString(),
        "-Djava.io.tmpdir="+temp,"-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),RemovalCrashFixture.class.getName(),
        System.getProperty("t02.connections"),scope.tenantId(),scope.orgId(),accepted.operationId(),marker.toString())
        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(temp.resolve(id()+"-child.log").toFile());
    String root=builder.environment().get("SystemRoot");builder.environment().clear();if(root!=null)builder.environment().put("SystemRoot",root);
    var child=builder.start();try{
      assertTrue(child.waitFor(40,java.util.concurrent.TimeUnit.SECONDS));assertEquals(66,child.exitValue());assertEquals("deleted-before-tombstone",Files.readString(marker));
      assertEquals("DELETING",store.get(scope,accepted.operationId()).status());assertEquals(PackageState.REMOVING,catalog.get(scope,row.operationId()).state());
      assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
    }finally{if(child.isAlive()){child.destroyForcibly();child.waitFor(5,java.util.concurrent.TimeUnit.SECONDS);}}
  }
  @Test void differentUploadOrRequestCannotReinstallRemovedDigestAndStaleGenerationCannotRemove() throws Exception {
    var row=install();var material=env.store.get(scope,row.sourceOperationId());byte[] bytes;
    try(var stored=env.objects.open(material.objectKey(),material.versionId())){bytes=stored.stream().readAllBytes();}
    var auth=new io.gewu.platform.packages.admission.security.TestIdentityRealm.Authentication(new io.gewu.platform.packages.admission.security.TestIdentityRealm.Account(actor.actorId(),false,
        io.gewu.platform.packages.admission.security.TestIdentityRealm.hash("isolated-removal-fixture"),java.time.Instant.now().plusSeconds(300),Map.of(scope,Set.of(io.gewu.platform.packages.admission.security.Permission.UPLOAD,io.gewu.platform.packages.admission.security.Permission.READ))),null);
    var service=new io.gewu.platform.packages.admission.application.AdmissionService(env.store,env.objects,temp,java.time.Clock.systemUTC());
    var second=service.begin(auth,new InstallContracts.UploadRequest(new RequestIdentity(new Identity(scope.spaceId()),new Identity(actor.actorId()),"PACKAGE_UPLOAD",new Identity(id())),null,null));
    service.receive(auth,scope.spaceId(),second.operationId().value(),new ByteArrayInputStream(bytes));
    error("CATALOG_GENERATION_CONFLICT",()->store.accept(scope,actor,id(),new PackageDigest(row.digest()),row.catalogGeneration()+1,"过时代次"));
    var accepted=accept(row,id());
    error("PACKAGE_REMOVAL_REQUESTED",()->catalog.accept(scope,actor,id(),second.operationId().value(),new PackageDigest(row.digest()),row.binding()));
    assertEquals("REMOVED",coordinator(env.objects).advance(scope,accepted.operationId()).status());
    error("PACKAGE_REMOVAL_REQUESTED",()->catalog.accept(scope,actor,id(),second.operationId().value(),new PackageDigest(row.digest()),row.binding()));
    // 第二次上传没有成为目录原材料，也没有移除授权；证明清理不按摘要批量删对象。
    var retained=env.store.get(scope,second.operationId().value());try(var stored=env.objects.open(retained.objectKey(),retained.versionId())){assertEquals(bytes.length,stored.size());}
  }
  static void error(String code,org.junit.jupiter.api.function.Executable action){assertEquals(code,assertThrows(AdmissionException.class,action).code());}
  static String id(){return UUID.randomUUID().toString();}
}
