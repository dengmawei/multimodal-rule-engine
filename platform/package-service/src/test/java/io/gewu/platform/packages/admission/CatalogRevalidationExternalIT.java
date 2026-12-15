package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.PackageState;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.domain.*;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.preview.domain.*;
import io.gewu.platform.packages.preview.persistence.*;
import io.gewu.platform.packages.validation.ValidationProfile;
import io.gewu.platform.verifier.ProcessSupervisor;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;

/** 真正安装后再停用；不直接写成功状态、报告或伪造进程结束。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS) @Timeout(120)
class CatalogRevalidationExternalIT {
  @TempDir(cleanup=org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path temp;
  final Scope scope=new Scope("revalidation-test-tenant","revalidate-"+id());
  final AuditActor original=new AuditActor("original-admin","test-workbench");
  final AuditActor manager=new AuditActor("review-admin","test-workbench");
  final String token=PackageDigest.ofBytes(new byte[]{9}).value();
  ExternalEnvironment env; InstallationMapper mapper; InstallationStore catalog;
  MyBatisCatalogLifecycleStore lifecycle; MyBatisPreviewGrantStore grants;
  final List<Map<String,Object>> evidence=new ArrayList<>();
  @BeforeAll void prepare() throws Exception {
    env=new ExternalEnvironment(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try(var connection=env.ds.getConnection()) {
      var runner=new org.apache.ibatis.jdbc.ScriptRunner(connection);
      runner.setLogWriter(null);runner.setErrorLogWriter(null);runner.setStopOnError(true);
      try(var input=new java.io.InputStreamReader(getClass().getResourceAsStream("/db/migration/V013__package_validation_inventory.sql"),StandardCharsets.UTF_8)){runner.runScript(input);}
    }
    var sessions=new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    mapper=sessions.getMapper(InstallationMapper.class);
    catalog=new MyBatisInstallationStore(mapper,env.mapper,env.tx);
    lifecycle=new MyBatisCatalogLifecycleStore(sessions.getMapper(CatalogLifecycleMapper.class),mapper,env.mapper,env.tx);
    grants=new MyBatisPreviewGrantStore(sessions.getMapper(PreviewGrantMapper.class),mapper,env.mapper,env.tx);
  }
  @AfterAll void close() throws Exception {
    try {Files.writeString(Path.of("target/t08-revalidation-facts.json"),tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(evidence));}
    finally {if(env!=null)env.close();}
  }
  Installation installed() throws Exception {return T08InstalledFixture.install(env,catalog,scope,original,temp);}
  Installation disable(Installation row){lifecycle.disable(scope,manager,id(),new PackageDigest(row.digest()),row.catalogGeneration(),"重新审核");return catalog.get(scope,row.operationId());}
  PreviewGrant open(Installation row){return grants.open(scope,original,new PreviewGrantStore.Open(id(),id(),id(),id(),row.digest(),row.catalogGeneration()),token,false,System.currentTimeMillis()+120000,System.currentTimeMillis());}
  InstallationCoordinator coordinator(Installation row,ValidationProfile profile) throws Exception {
    return coordinator(row,profile,catalog,new ProcessSupervisor());
  }
  InstallationCoordinator coordinator(Installation row,ValidationProfile profile,InstallationStore target,ProcessSupervisor supervisor) throws Exception {
    return new InstallationCoordinator(target,env.store,env.objects,
        new HostWorkspace(Files.createDirectory(temp.resolve(id())),"revalidation-host","revalidation-workspace"),profile,
        (scope.spaceId()+" "+row.digest()).getBytes(StandardCharsets.UTF_8),supervisor,"verification-service",Duration.ofSeconds(10),2);
  }
  Installation finish(InstallationCoordinator c,String operation,PackageState expected) throws Exception {
    long deadline=System.nanoTime()+Duration.ofSeconds(40).toNanos();
    while(System.nanoTime()<deadline){var progress=c.advance(scope,operation);if(progress.resourcesReleased()){assertEquals(expected,progress.row().state());return progress.row();}Thread.sleep(25);}
    throw new AssertionError("revalidation did not settle");
  }
  @Test void realRevalidationWithNewProfileAndAdministratorPreservesOldPageAndEvidence() throws Exception {
    var first=installed();var page=open(first);var old=catalog.attempt(scope,first.operationId(),first.attemptId());
    var inventory=catalog.inventory(scope,first.operationId());
    var held=grants.beginRead(scope,page.grantId(),id(),token,owner(),System.currentTimeMillis());
    var disabled=disable(first);String request=id();
    var profile=ValidationProfile.defaults().withEntryBytes(16L<<20);
    try(var c=coordinator(disabled,profile)){
      var receipt=catalog.revalidate(scope,manager,request,disabled.operationId(),disabled.attemptId(),disabled.catalogGeneration(),c.binding(),"新环境重验");
      assertEquals(PackageState.UPLOADED,catalog.get(scope,first.operationId()).state());
      assertEquals(receipt,catalog.revalidate(scope,manager,request,disabled.operationId(),disabled.attemptId(),disabled.catalogGeneration(),c.binding(),"新环境重验"));
      error("CATALOG_NOT_AVAILABLE",()->open(disabled));
      var owner=new PreviewRead.Owner(PackageDigest.ofBytes(new byte[]{3}).value(),ProcessHandle.current().pid(),ProcessHandle.current().info().startInstant().orElseThrow().toString());
      var read=grants.beginRead(scope,page.grantId(),id(),token,owner,System.currentTimeMillis());
      grants.endRead(scope,page.grantId(),read.readId(),owner);
      var reader=new io.gewu.platform.packages.preview.application.PreviewResourceReader(grants,env.store,catalog,env.objects,
          Files.createDirectory(temp.resolve(id())),ValidationProfile.defaults(),owner(),1<<20,2);
      assertTrue(reader.read(scope,page.grantId(),token,inventory.manifest().frontend().entry().value(),System.currentTimeMillis()).bytes().length>0);
      var enabled=finish(c,first.operationId(),PackageState.AVAILABLE);
      assertNotEquals(first.attemptId(),enabled.attemptId());assertTrue(enabled.catalogGeneration()>receipt.acceptedGeneration());
      assertEquals(old,catalog.attempt(scope,first.operationId(),first.attemptId()));
      assertEquals(inventory,catalog.inventory(scope,first.operationId()));
      assertNotEquals(old.inventoryDigest(),catalog.attempt(scope,first.operationId(),enabled.attemptId()).inventoryDigest());
      var currentInventory=catalog.attemptInventory(scope,first.operationId(),enabled.attemptId());
      assertEquals(profile.description(),currentInventory.profileDescription());
      assertEquals(inventory.entries(),currentInventory.entries());
      assertEquals(inventory,catalog.attemptInventory(scope,first.operationId(),first.attemptId()));
      assertTrue(grants.get(scope,page.grantId()).readOnly());
      var fresh=open(enabled);assertFalse(fresh.readOnly());
      grants.revoke(scope,fresh.grantId(),original);grants.release(scope,fresh.grantId(),original);
      assertEquals("READING",grants.read(scope,page.grantId(),held.readId()).state());
      grants.revoke(scope,page.grantId(),original);
      // 关闭意图不伪造原读取完成；先真正结算读取，再重复释放原页面。
      grants.endRead(scope,page.grantId(),held.readId(),owner());
      grants.release(scope,page.grantId(),original);grants.release(scope,page.grantId(),original);
      assertEquals(List.of("CATALOG"),env.store.activeUses(scope,first.sourceOperationId()).stream().map(AdmissionStore.MaterialUse::purpose).toList());
      assertEquals(original.actorId(),env.store.activeUses(scope,first.sourceOperationId()).get(0).actorId());
      assertEquals(receipt,catalog.revalidate(scope,manager,request,disabled.operationId(),disabled.attemptId(),disabled.catalogGeneration(),c.binding(),"新环境重验"));
      assertEquals(2,catalog.attempts(scope,first.operationId(),null,10).size());
      evidence.add(Map.of("scenario","T08-B-01","operation",first.operationId(),"oldAttempt",first.attemptId(),"newAttempt",enabled.attemptId(),"state",enabled.state().name(),"scope",scope.spaceId(),"generation",enabled.catalogGeneration()));
    }
  }
  @Test void auditRollbackConcurrentReplayStaleGenerationAndCancellationRetainResponsibility() throws Exception {
    var row=disable(installed());String request=id();var audit=spy(env.mapper);
    doThrow(new IllegalStateException("audit unavailable")).when(audit).audit(argThat(e->e.eventType().equals("INSTALL_REVALIDATION_REQUESTED")));
    var guarded=new MyBatisInstallationStore(mapper,audit,env.tx);
    try(var c=coordinator(row,ValidationProfile.defaults())) {
      assertThrows(IllegalStateException.class,()->guarded.revalidate(scope,manager,request,row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"重验"));
      assertEquals(PackageState.DISABLED,catalog.get(scope,row.operationId()).state());assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
      error("REVALIDATION_NOT_FOUND",()->catalog.revalidation(scope,manager.actorId(),request));
      error("REVALIDATION_PRECONDITION",()->catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration()-1,c.binding(),"过时代次"));
      var pool=java.util.concurrent.Executors.newFixedThreadPool(2);RevalidationReceipt receipt;
      try {
        java.util.concurrent.Callable<RevalidationReceipt> call=()->catalog.revalidate(scope,manager,request,row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"重验");
        var a=pool.submit(call);var b=pool.submit(call);receipt=a.get(20,java.util.concurrent.TimeUnit.SECONDS);assertEquals(receipt,b.get(20,java.util.concurrent.TimeUnit.SECONDS));
      } finally {pool.shutdownNow();}
      error("REQUEST_CONFLICT",()->catalog.revalidate(scope,manager,request,row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"不同内容"));
      error("REVALIDATION_PRECONDITION",()->catalog.revalidate(scope,original,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"并发重验"));
      catalog.requestCancel(scope,manager,id(),row.operationId(),receipt.materialUseId(),receipt.acceptedGeneration(),"取消重验");
      var cancelled=finish(c,row.operationId(),PackageState.REJECTED);assertEquals("INSTALL_CANCELLED",cancelled.errorCode());
      assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
      error("CATALOG_NOT_AVAILABLE",()->open(cancelled));
      catalog.revalidate(scope,manager,id(),row.operationId(),cancelled.attemptId(),cancelled.catalogGeneration(),c.binding(),"取消后重新验证");
      finish(c,row.operationId(),PackageState.AVAILABLE);
      evidence.add(Map.of("scenario","T08-B-02","operation",row.operationId(),"request",request,"cancelledAttempt",cancelled.attemptId()));
    }
  }
  @Test void realOpenResourceStreamSurvivesRevalidationAndPageCloseWaitsForItsEnd() throws Exception {
    var first=installed();var page=open(first);var objects=spy(env.objects);
    var opened=new java.util.concurrent.CountDownLatch(1);var resume=new java.util.concurrent.CountDownLatch(1);
    doAnswer(call->{
      ObjectStore.Stored stored=(ObjectStore.Stored)call.callRealMethod();opened.countDown();
      try {if(!resume.await(35,java.util.concurrent.TimeUnit.SECONDS))throw new java.io.IOException("test read gate timeout");}
      catch(Exception failure){stored.close();throw failure;}
      return stored;
    }).when(objects).open(any(),any());
    var reader=new io.gewu.platform.packages.preview.application.PreviewResourceReader(grants,env.store,catalog,objects,
        Files.createDirectory(temp.resolve(id())),ValidationProfile.defaults(),owner(),1<<20,2);
    var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      String entry=catalog.inventory(scope,first.operationId()).manifest().frontend().entry().value();
      var reading=pool.submit(()->reader.read(scope,page.grantId(),token,entry,System.currentTimeMillis()));
      assertTrue(opened.await(10,java.util.concurrent.TimeUnit.SECONDS));
      var row=disable(first);
      try(var c=coordinator(row,ValidationProfile.defaults())) {
        catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"已有读取中重验");
        finish(c,row.operationId(),PackageState.AVAILABLE);
      }
      assertFalse(reading.isDone());assertTrue(grants.get(scope,page.grantId()).readOnly());
      grants.revoke(scope,page.grantId(),original);
      error("RESOURCE_READ_ACTIVE",()->grants.release(scope,page.grantId(),original));
      resume.countDown();assertTrue(reading.get(15,java.util.concurrent.TimeUnit.SECONDS).bytes().length>0);
      grants.release(scope,page.grantId(),original);grants.release(scope,page.grantId(),original);
      assertEquals(1,env.store.activeUses(scope,first.sourceOperationId()).size());
      evidence.add(Map.of("scenario","T08-B-10","operation",first.operationId(),"grant",page.grantId()));
    } finally {resume.countDown();pool.shutdownNow();}
  }
  @Test void staticFailureDoesNotDiscardSuccessfulEvidenceOrOldReadOnlyPage() throws Exception {
    var first=installed();var page=open(first);var row=disable(first);var history=catalog.attempt(scope,row.operationId(),row.attemptId());
    try(var c=coordinator(row,ValidationProfile.defaults().withEntryBytes(1))) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"校验限额变化");
      var rejected=finish(c,row.operationId(),PackageState.REJECTED);
      assertEquals(history,catalog.attempt(scope,row.operationId(),row.attemptId()));
      assertTrue(catalog.get(scope,row.operationId()).manifestJson()!=null);
      error("CATALOG_NOT_AVAILABLE",()->open(rejected));
      var read=grants.beginRead(scope,page.grantId(),id(),token,owner(),System.currentTimeMillis());
      grants.endRead(scope,page.grantId(),read.readId(),owner());
      grants.revoke(scope,page.grantId(),original);grants.release(scope,page.grantId(),original);
      try(var retry=coordinator(rejected,ValidationProfile.defaults())) {
        catalog.revalidate(scope,manager,id(),row.operationId(),rejected.attemptId(),rejected.catalogGeneration(),retry.binding(),"恢复正确校验环境");
        finish(retry,row.operationId(),PackageState.AVAILABLE);
      }
      evidence.add(Map.of("scenario","T08-B-03","operation",row.operationId(),"rejectedAttempt",rejected.attemptId(),"error",rejected.errorCode()));
    }
  }
  @Test void acceptanceReplyLostQueriesOriginalResponsibilityAfterStoreRestart() throws Exception {
    var row=disable(installed());String request=id();
    // 在整个真实用例事务返回以后丢响应，不能在 acquire 的嵌套事务里抛错冒充提交未知。
    var uncertain=spy(new MyBatisInstallationStore(mapper,env.mapper,env.tx));
    doAnswer(call->{call.callRealMethod();throw new IllegalStateException("committed response lost");})
        .when(uncertain).revalidate(any(),any(),any(),any(),any(),anyLong(),any(),any());
    try(var c=coordinator(row,ValidationProfile.defaults())) {
      assertThrows(IllegalStateException.class,()->uncertain.revalidate(scope,manager,request,row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"未知结果"));
      var restarted=new MyBatisInstallationStore(mapper,env.mapper,env.tx);
      var receipt=restarted.revalidation(scope,manager.actorId(),request);
      assertEquals(receipt,restarted.revalidate(scope,manager,request,row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"未知结果"));
      finish(c,row.operationId(),PackageState.AVAILABLE);
      assertEquals(2,catalog.attempts(scope,row.operationId(),null,10).size());
      evidence.add(Map.of("scenario","T08-B-04","operation",row.operationId(),"request",request));
    }
  }
  @Test void revokedPolicyCannotExecuteButCancellationCanSettleNewCycle() throws Exception {
    var row=disable(installed());var supervisor=spy(new ProcessSupervisor());
    try(var allowed=coordinator(row,ValidationProfile.defaults());
        var denied=new InstallationCoordinator(catalog,env.store,env.objects,
            new HostWorkspace(Files.createDirectory(temp.resolve(id())),"denied-host","denied-workspace"),ValidationProfile.defaults(),
            new byte[0],supervisor,"verification-service",Duration.ofSeconds(10),2)) {
      var receipt=catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),allowed.binding(),"许可变化窗口");
      assertEquals("VALIDATION_POLICY_OR_RUNTIME_MISMATCH",denied.advance(scope,row.operationId()).reason());
      assertEquals(PackageState.UPLOADED,catalog.get(scope,row.operationId()).state());
      verify(supervisor,never()).start(any(),any(),any());
      catalog.requestCancel(scope,manager,id(),row.operationId(),receipt.materialUseId(),receipt.acceptedGeneration(),"撤销许可后取消");
      finish(denied,row.operationId(),PackageState.REJECTED);verify(supervisor,never()).start(any(),any(),any());
    }
  }
  @Test void publicationAuditFailureAndCleanupFailureRetainActualAttempt() throws Exception {
    var row=disable(installed());var audits=spy(env.mapper);var failAudit=new java.util.concurrent.atomic.AtomicBoolean(true);
    doAnswer(call->{AdmissionStore.AuditEvent e=call.getArgument(0);if(e.eventType().equals("INSTALL_AVAILABLE")&&failAudit.getAndSet(false))throw new IllegalStateException("publish audit unavailable");return call.callRealMethod();}).when(audits).audit(any());
    var guarded=spy(new MyBatisInstallationStore(mapper,audits,env.tx));
    var failCleanup=new java.util.concurrent.atomic.AtomicBoolean(true);
    doAnswer(call->{if(failCleanup.getAndSet(false))throw new IllegalStateException("cleanup persistence unavailable");return call.callRealMethod();}).when(guarded).finishCleanup(any(),any(),any(),any(),any());
    var supervisor=spy(new ProcessSupervisor());
    try(var c=coordinator(row,ValidationProfile.defaults(),guarded,supervisor)) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"发布与清理故障");
      assertThrows(IllegalStateException.class,()->finish(c,row.operationId(),PackageState.AVAILABLE));
      var validating=catalog.get(scope,row.operationId());assertEquals(PackageState.VALIDATING,validating.state());
      assertNull(mapper.attemptIndex(scope,row.operationId(),validating.attemptId()));
      error("CATALOG_NOT_AVAILABLE",()->open(validating));
      assertThrows(IllegalStateException.class,()->finish(c,row.operationId(),PackageState.AVAILABLE));
      var published=catalog.get(scope,row.operationId());assertEquals(PackageState.AVAILABLE,published.state());
      assertFalse(catalog.attempt(scope,row.operationId(),published.attemptId()).resourcesReleased());
      assertEquals(2,env.store.activeUses(scope,row.sourceOperationId()).size());
      var disabled=disable(published);
      error("VALIDATION_RESOURCES_NOT_RELEASED",()->catalog.revalidate(scope,manager,id(),row.operationId(),disabled.attemptId(),disabled.catalogGeneration(),c.binding(),"不能越过清理"));
      finish(c,row.operationId(),PackageState.DISABLED);
      verify(supervisor,times(1)).start(any(),any(),any());
      assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
      evidence.add(Map.of("scenario","T08-B-06","operation",row.operationId(),"attempt",published.attemptId()));
    }
  }
  @Test void actualEntryTimeoutLeavesCatalogClosedAndPreservesOriginalSuccessfulAttempt() throws Exception {
    var first=T08InstalledFixture.install(env,catalog,scope,original,temp,PackageState.AVAILABLE,
        io.gewu.platform.packages.validation.T05PackageFixture.slow(id()));
    var row=disable(first);
    try(var c=new InstallationCoordinator(catalog,env.store,env.objects,
        new HostWorkspace(Files.createDirectory(temp.resolve(id())),"timeout-host","timeout-workspace"),ValidationProfile.defaults(),
        (scope.spaceId()+" "+row.digest()).getBytes(StandardCharsets.UTF_8),new ProcessSupervisor(),"verification-service",Duration.ofSeconds(1),2)) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"真实进程限时");
      var failed=finish(c,row.operationId(),PackageState.REJECTED);
      assertNotEquals(row.attemptId(),failed.attemptId());assertNotNull(failed.reportJson());
      assertEquals("SUCCEEDED",catalog.attempt(scope,row.operationId(),row.attemptId()).outcome());
      error("CATALOG_NOT_AVAILABLE",()->open(failed));assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
      evidence.add(Map.of("scenario","T08-B-08","operation",row.operationId(),"attempt",failed.attemptId(),"error",failed.errorCode()));
    }
  }
  @Test void sameCoordinatorRetriesAfterCleanupMarkerDeletedWithoutQueryingClosedSession() throws Exception {
    var row=disable(installed());Path root=Files.createDirectory(temp.resolve(id()));
    var host=spy(new HostWorkspace(root,"cleanup-host","cleanup-workspace"));
    var once=new java.util.concurrent.atomic.AtomicBoolean(true);var supervisor=spy(new ProcessSupervisor());
    doAnswer(call->{
      var lease=spy((HostWorkspace.Lease)call.callRealMethod());
      doAnswer(cleanup->{
        if(once.getAndSet(false)) {
          InstallationAttempt attempt=cleanup.getArgument(0);
          Path directory=root.resolve(InstallationAttempt.directoryKey(attempt.operationId(),attempt.attemptId()));
          assertEquals(root.toRealPath(),directory.toRealPath().getParent());
          assertFalse(Files.exists(lease.processDirectory()),"真实 session 已结束并清除进程资源");
          Files.delete(directory.resolve("cleanup.authorized"));
          assertTrue(Files.exists(directory.resolve("owner.binding")));
          throw new java.io.IOException("injected transient failure before owner/root removal");
        }
        return cleanup.callRealMethod();
      }).when(lease).cleanup(any());
      return lease;
    }).when(host).acquire(any());
    try(var c=new InstallationCoordinator(catalog,env.store,env.objects,host,ValidationProfile.defaults(),
        (scope.spaceId()+" "+row.digest()).getBytes(StandardCharsets.UTF_8),supervisor,"verification-service",Duration.ofSeconds(10),2)) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"清理中断可重试");
      var failure=assertThrows(java.io.IOException.class,()->finish(c,row.operationId(),PackageState.AVAILABLE));
      assertEquals("injected transient failure before owner/root removal",failure.getMessage());
      var pending=catalog.get(scope,row.operationId());assertFalse(catalog.attempt(scope,row.operationId(),pending.attemptId()).resourcesReleased());
      assertEquals(2,env.store.activeUses(scope,row.sourceOperationId()).size());
      var done=finish(c,row.operationId(),PackageState.AVAILABLE);assertEquals(pending.attemptId(),done.attemptId());
      verify(supervisor,times(1)).start(any(),any(),any());assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
      evidence.add(Map.of("scenario","T08-B-R1","operation",row.operationId(),"attempt",done.attemptId()));
    }
  }
  @Test void completionObservationCannotAttachOldReleaseEvidenceToNewCycle() throws Exception {
    var row=disable(installed());var target=spy(catalog);var once=new java.util.concurrent.atomic.AtomicBoolean(true);
    var accepted=new java.util.concurrent.atomic.AtomicReference<RevalidationReceipt>();
    doAnswer(call->{
      call.callRealMethod();
      if(once.getAndSet(false)) {
        var disabled=disable(catalog.get(scope,row.operationId()));
        accepted.set(catalog.revalidate(scope,manager,id(),row.operationId(),disabled.attemptId(),disabled.catalogGeneration(),disabled.binding(),"清理提交后立即再验"));
      }
      return null;
    }).when(target).finishCleanup(any(),any(),any(),any(),any());
    try(var c=coordinator(row,ValidationProfile.defaults(),target,new ProcessSupervisor())) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"进度代次关联");
      try {
        var completed=finish(c,row.operationId(),PackageState.AVAILABLE);
        assertNotNull(completed.attemptId());assertNotEquals(row.attemptId(),completed.attemptId());
        assertTrue(catalog.attempt(scope,row.operationId(),completed.attemptId()).resourcesReleased());
        var current=catalog.get(scope,row.operationId());assertEquals(PackageState.UPLOADED,current.state());assertNull(current.attemptId());
        assertEquals(accepted.get().materialUseId(),current.materialUseId());
        assertEquals(2,env.store.activeUses(scope,row.sourceOperationId()).size());
        evidence.add(Map.of("scenario","T08-B-R2","operation",row.operationId(),"completedAttempt",completed.attemptId(),"nextUse",current.materialUseId()));
      } finally {
        if(accepted.get()!=null) {
          var current=catalog.get(scope,row.operationId());
          catalog.requestCancel(scope,manager,id(),row.operationId(),current.materialUseId(),current.catalogGeneration(),"测试结算下一周期");
          finish(c,row.operationId(),PackageState.REJECTED);
        }
      }
    }
  }
  @ParameterizedTest @ValueSource(strings={"unreachable","changed-bytes"})
  void originalMaterialReadFailureCannotPublishOrDropProtection(String mode) throws Exception {
    var row=disable(installed());var objects=spy(env.objects);var supervisor=spy(new ProcessSupervisor());
    doAnswer(call->{
      if(mode.equals("unreachable"))throw new java.io.IOException("injected object read unavailable");
      ObjectStore.Stored stored=(ObjectStore.Stored)call.callRealMethod();
      byte[] bytes;
      try(stored){bytes=stored.stream().readAllBytes();}
      bytes[bytes.length-1]^=1;
      // 故障注入仅改变读取返回值；MinIO 中受保护原件未被修改。
      return new ObjectStore.Stored(new java.io.ByteArrayInputStream(bytes),stored.size(),stored.versionId(),stored.etag());
    }).when(objects).open(any(),any());
    try(var c=new InstallationCoordinator(catalog,env.store,objects,
        new HostWorkspace(Files.createDirectory(temp.resolve(id())),"material-host","material-workspace"),ValidationProfile.defaults(),
        (scope.spaceId()+" "+row.digest()).getBytes(StandardCharsets.UTF_8),supervisor,"verification-service",Duration.ofSeconds(10),2)) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"材料读取故障");
      if(mode.equals("unreachable"))assertThrows(java.io.IOException.class,()->c.advance(scope,row.operationId()));
      else assertEquals("DIGEST_MISMATCH",assertThrows(io.gewu.platform.packages.validation.ValidationFailure.class,()->c.advance(scope,row.operationId())).diagnostic().code());
      var pending=catalog.get(scope,row.operationId());assertEquals(PackageState.VALIDATING,pending.state());
      assertFalse(catalog.attempt(scope,row.operationId(),pending.attemptId()).resourcesReleased());
      assertEquals(2,env.store.activeUses(scope,row.sourceOperationId()).size());verify(supervisor,never()).start(any(),any(),any());
      catalog.requestCancel(scope,manager,id(),row.operationId(),pending.materialUseId(),pending.catalogGeneration(),"不能读取则取消本次");
      finish(c,row.operationId(),PackageState.REJECTED);assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
      evidence.add(Map.of("scenario","T08-B-09-"+mode,"operation",row.operationId(),"attempt",pending.attemptId()));
    }
  }
  @ParameterizedTest @ValueSource(strings={"before-publication","after-publication","partial-cleanup"})
  void realCoordinatorJvmHaltResumesSameRevalidationAttempt(String cut) throws Exception {
    var row=disable(installed());var supervisor=spy(new ProcessSupervisor());
    Path root=Files.createDirectory(temp.resolve(id())),marker=temp.resolve(id()+".receipt");
    Path policy=Files.writeString(temp.resolve(id()+".policy"),scope.spaceId()+" "+row.digest());
    try(var c=new InstallationCoordinator(catalog,env.store,env.objects,
        new HostWorkspace(root,"t05-coordinator-host","t05-coordinator-workspace"),ValidationProfile.defaults(),Files.readAllBytes(policy),
        supervisor,"verification-service",Duration.ofSeconds(10),2)) {
      catalog.revalidate(scope,manager,id(),row.operationId(),row.attemptId(),row.catalogGeneration(),c.binding(),"服务故障续接");
      var builder=new ProcessBuilder(io.gewu.platform.verifier.RuntimeLayout.currentExplodedOrPlainJars().javaExecutable().toString(),
          "-Djava.io.tmpdir="+Files.createDirectory(temp.resolve(id()+"-child-temp")),
          "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),CoordinatorCrashFixture.class.getName(),
          System.getProperty("t02.connections"),root.toString(),scope.tenantId(),scope.orgId(),row.operationId(),policy.toString(),marker.toString(),cut)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(temp.resolve(id()+"-child.log").toFile());
      String systemRoot=builder.environment().get("SystemRoot"),windir=builder.environment().get("WINDIR");builder.environment().clear();
      if(systemRoot!=null)builder.environment().put("SystemRoot",systemRoot);if(windir!=null)builder.environment().put("WINDIR",windir);
      var child=builder.start();
      try {
        assertTrue(child.waitFor(40,java.util.concurrent.TimeUnit.SECONDS));assertEquals(66,child.exitValue());assertEquals(cut,Files.readString(marker));
        var pending=catalog.get(scope,row.operationId());
        assertFalse(catalog.attempt(scope,row.operationId(),pending.attemptId()).resourcesReleased());
        assertEquals(2,env.store.activeUses(scope,row.sourceOperationId()).size());
        var done=finish(c,row.operationId(),PackageState.AVAILABLE);assertEquals(pending.attemptId(),done.attemptId());
        verify(supervisor,never()).start(any(),any(),any());
        assertEquals(1,env.store.activeUses(scope,row.sourceOperationId()).size());
        evidence.add(Map.of("scenario","T08-B-07-"+cut,"operation",row.operationId(),"attempt",done.attemptId(),"childExit",66));
      } finally {if(child.isAlive()){child.destroyForcibly();child.waitFor(10,java.util.concurrent.TimeUnit.SECONDS);}}
    }
  }
  PreviewRead.Owner owner(){return new PreviewRead.Owner(token,ProcessHandle.current().pid(),ProcessHandle.current().info().startInstant().orElseThrow().toString());}
  static String id(){return UUID.randomUUID().toString();}
  static void error(String code,org.junit.jupiter.api.function.Executable call){assertEquals(code,assertThrows(AdmissionException.class,call).code());}
}
