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
import io.gewu.platform.packages.lifecycle.domain.*;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.preview.domain.*;
import io.gewu.platform.packages.preview.persistence.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;

@TestInstance(TestInstance.Lifecycle.PER_CLASS) @Timeout(90)
class CatalogLifecycleExternalIT {
  @TempDir(cleanup=org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path temp;
  final Scope scope=new Scope("t08-test-tenant","disable-"+id());
  final AuditActor actor=new AuditActor("t08-admin","t08-workbench");
  final String token=PackageDigest.ofBytes(new byte[]{8}).value();
  ExternalEnvironment env;InstallationMapper installations;InstallationStore catalog;
  CatalogLifecycleMapper actions;PreviewGrantMapper grantMapper;MyBatisPreviewGrantStore grants;
  CatalogLifecycleStore lifecycle;final List<CatalogAction> evidence=new ArrayList<>();
  @BeforeAll void prepare() throws Exception {
    env=new ExternalEnvironment(Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))));
    try(var connection=env.ds.getConnection()){
      var runner=new ScriptRunner(connection);runner.setLogWriter(null);runner.setErrorLogWriter(null);runner.setStopOnError(true);
      for(String file:List.of("V010__wp01_t06_preview.sql","V011__wp01_t06_preview_gate.sql","V012__wp01_t08_catalog_action.sql", "V013__package_validation_inventory.sql"))
        try(var input=new InputStreamReader(getClass().getResourceAsStream("/db/migration/"+file),StandardCharsets.UTF_8)){runner.runScript(input);}
    }
    var sessions=new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
    installations=sessions.getMapper(InstallationMapper.class);catalog=new MyBatisInstallationStore(installations,env.mapper,env.tx);
    actions=sessions.getMapper(CatalogLifecycleMapper.class);grantMapper=sessions.getMapper(PreviewGrantMapper.class);
    grants=new MyBatisPreviewGrantStore(grantMapper,installations,env.mapper,env.tx);
    lifecycle=new MyBatisCatalogLifecycleStore(actions,installations,env.mapper,env.tx);
  }
  @AfterAll void close() throws Exception {
    try{Files.writeString(Path.of("target/t08-disable-facts.json"),tools.jackson.databind.json.JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(evidence));}
    finally{if(env!=null)env.close();}
  }
  Installation install() throws Exception {return T08InstalledFixture.install(env,catalog,scope,actor,temp);}
  PreviewGrant open(Installation row){return grants.open(scope,actor,new PreviewGrantStore.Open(id(),id(),id(),id(),row.digest(),row.catalogGeneration()),token,false,System.currentTimeMillis()+60000,System.currentTimeMillis());}
  @Test void committedDisableIsReplayableProtectsExistingUsesAndDoesNotReenableOnInstall() throws Exception {
    var installed=install();var page=open(installed);String request=id();
    var read=grants.beginRead(scope,page.grantId(),id(),token,owner(),System.currentTimeMillis());
    try {
      var first=lifecycle.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"停用核查");evidence.add(first);
      assertEquals("SUCCEEDED",first.status());assertEquals(installed.catalogGeneration()+1,first.acceptedGeneration());
      assertEquals(first,lifecycle.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"停用核查"));
      assertEquals(first,new MyBatisCatalogLifecycleStore(actions,installations,env.mapper,env.tx).byRequest(scope,actor,request));
      assertEquals(PackageState.DISABLED,catalog.catalog(scope,new PackageDigest(installed.digest())).state());
      assertTrue(grants.get(scope,page.grantId()).readOnly());assertEquals("ACTIVE",grants.get(scope,page.grantId()).state());
      assertEquals("READING",grants.read(scope,page.grantId(),read.readId()).state());
      assertEquals(3,env.store.activeUses(scope,installed.sourceOperationId()).size());
      error("CATALOG_NOT_AVAILABLE",()->open(installed));
      var repeated=catalog.accept(scope,AuditActor.user(actor.actorId()),id(),installed.sourceOperationId(),new PackageDigest(installed.digest()),installed.binding());
      assertEquals(PackageState.DISABLED,repeated.state());assertEquals(first.acceptedGeneration(),repeated.catalogGeneration());
      assertEquals(1,auditCount(first.operationId()));
      error("REQUEST_CONFLICT",()->lifecycle.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"不同原因"));
      error("CATALOG_ACTION_HOLDER_MISMATCH",()->lifecycle.byRequest(scope,new AuditActor(actor.actorId(),"another-service"),request));
      assertNull(lifecycle.byRequest(new Scope(scope.tenantId(),"other-org"),actor,request));
    } finally {grants.endRead(scope,page.grantId(),read.readId(),owner());grants.revoke(scope,page.grantId(),actor);grants.release(scope,page.grantId(),actor);}
  }
  @Test void auditFailureRollsBackCatalogOperationAndReadOnlyChange() throws Exception {
    var installed=install();var page=open(installed);String request=id();var audited=spy(env.mapper);
    doThrow(new IllegalStateException("injected local audit unavailable")).when(audited).audit(any());
    var broken=new MyBatisCatalogLifecycleStore(actions,installations,audited,env.tx);
    try {
      assertThrows(IllegalStateException.class,()->broken.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"核查"));
      assertNull(lifecycle.byRequest(scope,actor,request));assertEquals(PackageState.AVAILABLE,catalog.get(scope,installed.operationId()).state());
      assertFalse(grants.get(scope,page.grantId()).readOnly());assertEquals(installed.catalogGeneration(),catalog.get(scope,installed.operationId()).catalogGeneration());
      error("CATALOG_GENERATION_CONFLICT",()->lifecycle.disable(scope,actor,id(),new PackageDigest(installed.digest()),installed.catalogGeneration()+1,"核查"));
    } finally {grants.revoke(scope,page.grantId(),actor);grants.release(scope,page.grantId(),actor);}
  }
  @Test void disableBetweenPublicationAndCleanupRetainsRecoverableCleanupResponsibility() throws Exception {
    var observed=spy(catalog);var scheduled=new java.util.concurrent.atomic.AtomicBoolean();
    doAnswer(call->{
      Installation published=(Installation)call.callRealMethod();
      var action=lifecycle.disable(scope,actor,id(),new PackageDigest(published.digest()),published.catalogGeneration(),"发布后立即停用");evidence.add(action);
      String fingerprint=installations.workspaceFingerprint(scope,published.operationId(),published.attemptId());
      scheduled.set(catalog.candidates(published.ownerHostId(),new PackageDigest(fingerprint),published.binding(),null,100)
          .stream().anyMatch(row->row.operationId().equals(published.operationId())));
      return catalog.get(scope,published.operationId());
    }).when(observed).publish(any(),any(),any());
    var disabled=T08InstalledFixture.install(env,observed,scope,actor,temp,PackageState.DISABLED);
    assertTrue(scheduled.get(),"disabled catalog must retain pending cleanup scheduling");
    assertTrue(catalog.attempt(scope,disabled.operationId(),disabled.attemptId()).resourcesReleased());
    assertEquals(List.of("CATALOG"),env.store.activeUses(scope,disabled.sourceOperationId()).stream().map(AdmissionStore.MaterialUse::purpose).toList());
  }
  @Test void concurrentSameRequestHasOneDurableAction() throws Exception {
    var installed=install();String request=id();var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Callable<CatalogAction> call=()->lifecycle.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"并发核查");
      var a=pool.submit(call);var b=pool.submit(call);var first=a.get(20,java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(first,b.get(20,java.util.concurrent.TimeUnit.SECONDS));assertEquals(1,auditCount(first.operationId()));evidence.add(first);
      assertEquals(installed.catalogGeneration()+1,catalog.get(scope,installed.operationId()).catalogGeneration());
    } finally {pool.shutdownNow();}
  }
  @Test void exceptionAfterActualCommitIsResolvedByOriginalRequestAfterStoreRecreation() throws Exception {
    var installed=install();String request=id();
    var lost=new org.springframework.transaction.support.TransactionTemplate(env.tx.getTransactionManager()){
      @Override public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> callback){
        super.execute(callback);throw new IllegalStateException("injected response lost after actual commit");
      }
    };
    var uncertain=new MyBatisCatalogLifecycleStore(actions,installations,env.mapper,lost);
    assertThrows(IllegalStateException.class,()->uncertain.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"提交应答未知"));
    var restarted=new MyBatisCatalogLifecycleStore(actions,installations,env.mapper,env.tx);
    var receipt=restarted.byRequest(scope,actor,request);assertNotNull(receipt);assertEquals("SUCCEEDED",receipt.status());
    assertEquals(receipt,restarted.disable(scope,actor,request,new PackageDigest(installed.digest()),installed.catalogGeneration(),"提交应答未知"));
    assertEquals(1,auditCount(receipt.operationId()));assertEquals(receipt.acceptedGeneration(),catalog.get(scope,installed.operationId()).catalogGeneration());evidence.add(receipt);
  }
  @Test void disableCommitWinsAgainstAnAlreadyWaitingPreviewOpen() throws Exception {
    var installed=install();var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
    var acquiring=new java.util.concurrent.CountDownLatch(1);var observedMaterials=spy(env.mapper);
    doAnswer(call->{acquiring.countDown();return call.callRealMethod();}).when(observedMaterials).lock(eq(scope),eq(installed.sourceOperationId()));
    var racingGrants=new MyBatisPreviewGrantStore(grantMapper,installations,observedMaterials,env.tx);
    var observed=spy(actions);
    doAnswer(call->{var result=call.callRealMethod();entered.countDown();assertTrue(release.await(10,java.util.concurrent.TimeUnit.SECONDS));return result;}).when(observed).disableCatalog(any(),anyString(),anyLong());
    var slow=new MyBatisCatalogLifecycleStore(observed,installations,env.mapper,env.tx);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var disabling=pool.submit(()->slow.disable(scope,actor,id(),new PackageDigest(installed.digest()),installed.catalogGeneration(),"竞争核查"));
      assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));
      var opening=pool.submit(()->racingGrants.open(scope,actor,new PreviewGrantStore.Open(id(),id(),id(),id(),installed.digest(),installed.catalogGeneration()),token,false,System.currentTimeMillis()+60000,System.currentTimeMillis()));
      assertTrue(acquiring.await(10,java.util.concurrent.TimeUnit.SECONDS));assertFalse(opening.isDone());release.countDown();
      evidence.add(disabling.get(20,java.util.concurrent.TimeUnit.SECONDS));
      var failed=assertThrows(java.util.concurrent.ExecutionException.class,()->opening.get(20,java.util.concurrent.TimeUnit.SECONDS));
      assertEquals("CATALOG_NOT_AVAILABLE",((AdmissionException)failed.getCause()).code());assertEquals(1,env.store.activeUses(scope,installed.sourceOperationId()).size());
    } finally{release.countDown();pool.shutdownNow();}
  }
  int auditCount(String operation) throws Exception {
    // Evidence-only query, not production business SQL.
    try(var connection=env.ds.getConnection();var statement=connection.prepareStatement("SELECT COUNT(*) FROM package_operation_audit WHERE operation_id=? AND event_type='CATALOG_DISABLED'")){
      statement.setString(1,operation);try(var rs=statement.executeQuery()){rs.next();return rs.getInt(1);}
    }
  }
  PreviewRead.Owner owner(){return new PreviewRead.Owner(token,ProcessHandle.current().pid(),ProcessHandle.current().info().startInstant().orElseThrow().toString());}
  static String id(){return UUID.randomUUID().toString();}
  static void error(String code,org.junit.jupiter.api.function.Executable action){assertEquals(code,assertThrows(AdmissionException.class,action).code());}
}
