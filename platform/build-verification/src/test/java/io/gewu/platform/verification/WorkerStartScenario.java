package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 真正运行 Worker 制品，确认到包服务取材和 SDK 工厂生命周期。 */
final class WorkerStartScenario implements AutoCloseable {
  static final int EXPIRY_SCENARIO_PERMIT_MILLIS=4000;
  static final int AUDIT_FAULT_PERMIT_MILLIS=15000;
  private final HttpServer proxy;
  private final ExecutorService proxyExecutor;
  private final HttpClient client;
  private final String workerOrigin;
  private final String controlToken = UUID.randomUUID().toString();
  private final Path marker;
  private final Path workspace;
  private final Path root;
  private final Path evidence;
  private final List<Process> owned;
  private final Properties settings;
  private final AtomicInteger preparations = new AtomicInteger();
  private final AtomicInteger successfulPreparations = new AtomicInteger();
  private final AtomicInteger dropped = new AtomicInteger();
  private final AtomicInteger unitPosts = new AtomicInteger();
  private final AtomicInteger closePosts = new AtomicInteger();
  private final AtomicInteger roundPosts = new AtomicInteger();
  private final CountDownLatch candidateReadyArrived=new CountDownLatch(1);
  private final CountDownLatch releaseCandidateReady=new CountDownLatch(1);
  private final CountDownLatch auditPermitReplyHeld=new CountDownLatch(1);
  private final CountDownLatch releaseAuditPermitReply=new CountDownLatch(1);
  private volatile String heldCandidateCommand;
  private Process worker;
  private Path replacementRoot;

  WorkerStartScenario(HttpClient client, Path root, Path evidence, String packageOrigin, String packageToken, Path profile,
      List<Process> owned) throws Exception {
    this.client = client;
    this.root = root;
    this.evidence = evidence;
    this.owned = owned;
    int port = port();
    workerOrigin="http://127.0.0.1:"+port;
    marker=root.resolve("worker-service-tmp/sample-worker-lifecycle.txt");
    workspace=Files.createDirectory(root.resolve("worker-workspace"));
    var runtime = new Properties();
    runtime.setProperty("worker.id","sample-worker");
    runtime.setProperty("control.token",controlToken);
    runtime.setProperty("packages.origin",packageOrigin);
    runtime.setProperty("packages.token",packageToken);
    runtime.setProperty("workspace.directory",workspace.toString());
    runtime.setProperty("sample.profile-file",profile.toString());
    runtime.setProperty("request.timeout-millis","24000");
    settings=base(port);
    settings.setProperty("gewu.worker-preparation.enabled","true");
    settings.setProperty("gewu.worker-preparation.runtime-file",save(root.resolve("worker-private.properties"),runtime).toString());
    proxy=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    proxyExecutor=Boolean.getBoolean("wp06.candidateRetarget") ? Executors.newFixedThreadPool(4) : null;
    if (proxyExecutor!=null) proxy.setExecutor(proxyExecutor);
    proxy.createContext("/internal/worker/",exchange -> {
      try(exchange) {
        var builder=HttpRequest.newBuilder(URI.create(workerOrigin+exchange.getRequestURI()))
            .timeout(Duration.ofSeconds(40)).header("Content-Type","application/json");
        String auth=exchange.getRequestHeaders().getFirst("X-Gewu-Worker-Control-Authorization");
        if (auth!=null) builder.header("X-Gewu-Worker-Control-Authorization",auth);
        byte[] body=exchange.getRequestBody().readAllBytes();
        var result=client.send(builder.method(exchange.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(body)).build(),
            HttpResponse.BodyHandlers.ofByteArray());
        if (exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getPath().equals("/internal/worker/preparations")) {
          preparations.incrementAndGet();
          int prepared=result.statusCode()==200 ? successfulPreparations.incrementAndGet() : 0;
          if (prepared==1 || Boolean.getBoolean("wp06.takeover") && prepared==2) {
            dropped.incrementAndGet();
            exchange.sendResponseHeaders(502,-1);
            return;
          }
        }
        if (exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getPath().equals("/internal/worker/preparations/close")
            && closePosts.incrementAndGet()==1 && result.statusCode()==200) {
          exchange.sendResponseHeaders(502,-1);
          return;
        }
        if (exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getPath().equals("/internal/worker/initial-units")) {
          if (unitPosts.incrementAndGet()==1 && result.statusCode()==200) {
            exchange.sendResponseHeaders(502,-1);
            return;
          }
          if (result.statusCode()==200 && heldCandidateCommand!=null
              && heldCandidateCommand.equals(JsonMapper.builder().build().readTree(body).path("commandId").asText())) {
            // 缓存实际 Worker 就绪响应，直到控制面已持久替换候选，再交给原等待请求。
            candidateReadyArrived.countDown();
            if (!releaseCandidateReady.await(38,TimeUnit.SECONDS)) {
              exchange.sendResponseHeaders(504,-1);
              return;
            }
          }
        }
        if (exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getPath().equals("/internal/worker/sample-round")) {
          int round=roundPosts.incrementAndGet();
          if ((round==1 || Boolean.getBoolean("wp07.pause") && round==4) && result.statusCode()==200) {
            exchange.sendResponseHeaders(502,-1);
            return;
          }
          if (round==2 && Boolean.getBoolean("wp08.expireCommitPermit") && result.statusCode()==200) {
            // 延迟已经生成的真实 Worker 回执，保留原轮次身份与业务输入。
            if (Boolean.getBoolean("wp08.auditFaultDuringPermit")) {
              auditPermitReplyHeld.countDown();
              if (!releaseAuditPermitReply.await(38,TimeUnit.SECONDS)) {
                exchange.sendResponseHeaders(504,-1);
                return;
              }
            } else Thread.sleep(EXPIRY_SCENARIO_PERMIT_MILLIS+1000L);
          }
        }
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(result.statusCode(),result.body().length);
        exchange.getResponseBody().write(result.body());
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      startWorker();
      assertEquals(403,send("/internal/worker/identity",false).statusCode());
      assertEquals(200,send("/internal/worker/identity",true).statusCode());
      proxy.start();
    } catch (Exception | AssertionError failure) {
      close();
      throw failure;
    }
  }

  void configureControl(Properties runtime,Properties controlSettings) {
    runtime.setProperty("worker.origin","http://127.0.0.1:"+proxy.getAddress().getPort());
    runtime.setProperty("worker.token",controlToken);
    runtime.setProperty("worker.timeout-millis","45000");
    controlSettings.setProperty("gewu.run-start.worker-enabled","true");
  }

  void requireResponseDropped() { assertEquals(1,dropped.get()); }

  void awaitHeldAuditPermitReply() throws InterruptedException {
    assertTrue(auditPermitReplyHeld.await(15,TimeUnit.SECONDS),"actual Worker result was not held");
  }

  void releaseHeldAuditPermitReply() { releaseAuditPermitReply.countDown(); }

  void verifyNoPreparation() throws Exception {
    assertEquals(0,preparations.get());
    assertFalse(Files.exists(marker));
    try (var files=Files.list(workspace)) { assertEquals(0,files.count()); }
  }

  void verifyUnitPosts(int expected) { assertEquals(expected,unitPosts.get()); }

  void verifyPrepared(JsonNode prepared,JsonNode run) throws Exception {
    assertEquals("OPERATORS_PREPARED",prepared.path("state").asText());
    assertEquals(run.path("operationId"),prepared.path("operationId"));
    assertEquals(1,preparations.get());
    if (Boolean.getBoolean("wp05.state")) assertEquals(List.of("OPEN stat"),Files.readAllLines(marker));
    else {
      assertEquals(Set.of("OPEN clean-a","OPEN clean-b"),Set.copyOf(Files.readAllLines(marker)));
      assertEquals(2,Files.readAllLines(marker).size());
    }
    assertEquals(200,send(queryPath(prepared),true).statusCode());
    persisted(prepared,"OPERATORS_PREPARED");
  }

  Map<String,Object> verifyClosed(JsonNode prepared) throws Exception {
    return verifyClosed(prepared,2);
  }

  Map<String,Object> verifyClosed(JsonNode prepared,int handled) throws Exception {
    assertEquals(1,preparations.get());
    assertEquals(2,closePosts.get());
    assertEquals(handled+1,roundPosts.get(),"lost response causes one additional round request; durable replay causes none");
    var lifecycle=Files.readAllLines(marker);
    int afterEvents=2+2*handled;
    assertEquals(afterEvents+2,lifecycle.size());
    var events=new ArrayList<String>();
    for (int i=0;i<handled;i++) events.addAll(List.of("EVENT clean-a","EVENT clean-b"));
    assertEquals(events,lifecycle.subList(2,afterEvents));
    assertEquals(Set.of("CLOSE clean-a","CLOSE clean-b"),Set.copyOf(lifecycle.subList(afterEvents,afterEvents+2)));
    try(var files=Files.list(workspace)) { assertEquals(0,files.count()); }
    var closed=JsonMapper.builder().build().readTree(send(queryPath(prepared),true).body());
    assertEquals("CLOSED",closed.path("state").asText());
    persisted(prepared,"CLOSED");
    String closeProof=Boolean.getBoolean("wp08.partialCleanup") ? "partialCleanupRetried" : "closeResponseLostAndReconciled";
    return Map.of("realWorkerPrepared",true,"prepareResponseLostAfterSuccess",true,"workerPreparePosts",preparations.get(),
        closeProof,true,"workerOwnedFilesReleased",true,"storedCommand",prepared,"operatorLifecycle",lifecycle);
  }

  Path retainCleanupMember() throws Exception {
    try (var files=Files.list(workspace)) {
      var directories=files.filter(path -> Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)).toList();
      assertEquals(1,directories.size());
      return Files.writeString(directories.get(0).resolve("retained-test-material"),"test-owned residual",
          StandardOpenOption.CREATE_NEW);
    }
  }

  void verifyClosing(JsonNode prepared) throws Exception {
    var response=send(queryPath(prepared),true);
    assertEquals(200,response.statusCode());
    var observed=JsonMapper.builder().build().readTree(response.body());
    assertEquals("CLOSING",observed.path("state").asText());
    assertEquals(prepared.path("commandDigest"),observed.path("commandDigest"));
  }

  List<String> verifyStatisticsClosed(JsonNode prepared) throws Exception {
    boolean drainedTail=Boolean.getBoolean("wp07.stopWhilePausing");
    assertEquals(drainedTail ? 8 : Boolean.getBoolean("wp07.pause") ? 7 : 6,roundPosts.get());
    assertEquals(2,closePosts.get());
    var events=Files.readAllLines(marker);
    var expected=new ArrayList<>(List.of("OPEN stat","EVENT stat","EVENT stat","EVENT stat","ROLLBACK stat","EVENT stat"));
    if (drainedTail) expected.add("EVENT stat");
    expected.add("CLOSE stat");
    assertEquals(expected,events);
    persisted(prepared,"CLOSED");
    return events;
  }

  List<String> statisticsLifecycle() throws Exception { return Files.readAllLines(marker); }

  private void persisted(JsonNode command,String state) throws Exception {
    try(var db=evidenceConnection(); var query=db.prepareStatement(
        "SELECT session_id,command_digest,state FROM task_worker_preparation WHERE operation_id=? AND command_id=?")) {
      query.setString(1,command.path("operationId").asText());
      query.setString(2,command.path("commandId").asText());
      try(var rows=query.executeQuery()) {
        assertTrue(rows.next());
        assertEquals(command.path("sessionId").asText(),rows.getString(1));
        assertEquals(command.path("commandDigest").asText(),rows.getString(2));
        assertEquals(state,rows.getString(3));
        assertFalse(rows.next());
      }
    }
  }

  private String queryPath(JsonNode command) {
    return "/internal/worker/sessions/"+command.path("sessionId").asText()+"/preparations/"+command.path("commandId").asText();
  }

  private void startWorker() throws Exception {
    worker=start("worker-service",root,evidence,settings);
    owned.add(worker);
    awaitHttp(client,workerOrigin,worker);
  }

  Map<String,Object> replaceForRecovery() throws Exception {
    long originalPid=worker.pid();
    worker.destroyForcibly();
    assertTrue(worker.waitFor(15,java.util.concurrent.TimeUnit.SECONDS));
    int originalExit=worker.exitValue();
    var realRoot=root.toRealPath();
    var originalWorkspace=workspace.toRealPath();
    assertEquals(realRoot,originalWorkspace.getParent());
    // 撤下 A 的原工作路径，保留旧文件用于故障证据；B 只配置自己的新目录。
    Files.move(originalWorkspace,realRoot.resolve("withdrawn-worker-workspace"));
    assertFalse(Files.exists(workspace));
    startReplacement("replacement-worker");
    assertNotEquals(originalPid,worker.pid());
    return Map.of("originalPid",originalPid,"originalExit",originalExit,"replacementPid",worker.pid(),
        "separateWorkspace",true,"originalWorkspaceWithdrawn",true);
  }

  Map<String,Object> losePreparedCandidate(JsonNode candidate) throws Exception {
    String path="/internal/worker/sessions/"+candidate.path("targetSessionId").asText()+"/preparations/"
        +candidate.path("targetCommandId").asText();
    var proof=send(path,true);
    assertEquals(200,proof.statusCode());
    assertEquals("OPERATORS_PREPARED",JsonMapper.builder().build().readTree(proof.body()).path("state").asText());
    var failedRoot=replacementRoot;
    assertEquals(List.of("OPEN stat"),Files.readAllLines(failedRoot.resolve("worker-service-tmp/sample-worker-lifecycle.txt")));
    long failed=worker.pid();
    worker.destroyForcibly();
    assertTrue(worker.waitFor(15,java.util.concurrent.TimeUnit.SECONDS));
    // 保留失败候选的磁盘与日志；下一候选使用全新目录，不能把故障当作关闭回执。
    startReplacement("successor-worker");
    assertNotEquals(failed,worker.pid());
    return Map.of("failedCandidatePid",failed,"successorPid",worker.pid(),"failedCandidateWasPrepared",true,
        "failedCandidateWorkspaceRetained",Files.isDirectory(failedRoot.resolve("workspace")));
  }

  void withholdReadyFor(JsonNode candidate) { heldCandidateCommand=candidate.path("targetCommandId").asText(); }
  boolean awaitWithheldReady() throws InterruptedException { return candidateReadyArrived.await(20,TimeUnit.SECONDS); }
  void releaseWithheldReady() { releaseCandidateReady.countDown(); }

  void requireCandidateUnprepared(JsonNode candidate) throws Exception {
    String path="/internal/worker/sessions/"+candidate.path("targetSessionId").asText()+"/preparations/"
        +candidate.path("targetCommandId").asText();
    assertEquals(404,send(path,true).statusCode());
    try (var files=Files.list(replacementRoot.resolve("workspace"))) { assertEquals(0,files.count()); }
  }

  private void startReplacement(String workerId) throws Exception {
    replacementRoot=Files.createDirectory(root.resolve(workerId));
    var runtime=new Properties();
    try (var reader=Files.newBufferedReader(root.resolve("worker-private.properties"))) { runtime.load(reader); }
    runtime.setProperty("worker.id",workerId);
    runtime.setProperty("workspace.directory",Files.createDirectory(replacementRoot.resolve("workspace")).toString());
    settings.setProperty("gewu.worker-preparation.runtime-file",save(replacementRoot.resolve("private.properties"),runtime).toString());
    worker=start("worker-service",replacementRoot,evidence,settings);
    owned.add(worker);
    awaitHttp(client,workerOrigin,worker);
  }

  Map<String,Object> verifyRecoveredStatisticsClosed(boolean inheritedTail) throws Exception {
    return verifyRecoveredStatisticsClosed(inheritedTail ? List.of("OPEN stat","CLOSE stat")
        : List.of("OPEN stat","ROLLBACK stat","EVENT stat","CLOSE stat"));
  }

  Map<String,Object> verifyRecoveredSingleLaneClosed() throws Exception {
    assertEquals(2,successfulPreparations.get());
    assertEquals(2,preparations.get());
    assertEquals(4,roundPosts.get(),"one lost Worker response and three rounds; a lost control response adds no Worker call");
    assertEquals(2,closePosts.get());
    var original=Files.readAllLines(marker);
    assertEquals(4,original.size());
    assertEquals(Set.of("OPEN clean-a","OPEN clean-b"),Set.copyOf(original.subList(0,2)));
    assertEquals(List.of("EVENT clean-a","EVENT clean-b"),original.subList(2,4));
    var replacement=Files.readAllLines(replacementRoot.resolve("worker-service-tmp/sample-worker-lifecycle.txt"));
    assertEquals(8,replacement.size());
    assertEquals(Set.of("OPEN clean-a","OPEN clean-b"),Set.copyOf(replacement.subList(0,2)));
    assertEquals(List.of("EVENT clean-a","EVENT clean-b","EVENT clean-a","EVENT clean-b"),replacement.subList(2,6));
    assertEquals(Set.of("CLOSE clean-a","CLOSE clean-b"),Set.copyOf(replacement.subList(6,8)));
    try (var files=Files.list(replacementRoot.resolve("workspace"))) { assertEquals(0,files.count()); }
    return Map.of("original",original,"replacement",replacement,"workerRoundPosts",roundPosts.get());
  }

  Map<String,Object> verifyPauseRecoveryClosed(boolean replay) throws Exception {
    return verifyRecoveredStatisticsClosed(replay ? List.of("OPEN stat","ROLLBACK stat","EVENT stat","EVENT stat","CLOSE stat")
        : List.of("OPEN stat","EVENT stat","CLOSE stat"));
  }

  private Map<String,Object> verifyRecoveredStatisticsClosed(List<String> expectedReplacement) throws Exception {
    int fulfilled=Boolean.getBoolean("wp06.candidateRetarget") ? 3 : 2;
    assertEquals(fulfilled,successfulPreparations.get(),"each distinct candidate must prepare only once");
    assertEquals(fulfilled+(Boolean.getBoolean("wp06.materialFaults") ? 1 : 0),preparations.get());
    var original=Files.readAllLines(marker);
    assertEquals(List.of("OPEN stat","EVENT stat","EVENT stat","EVENT stat","ROLLBACK stat","EVENT stat"),original);
    var replacement=Files.readAllLines(replacementRoot.resolve("worker-service-tmp/sample-worker-lifecycle.txt"));
    assertEquals(expectedReplacement,replacement);
    try (var files=Files.list(replacementRoot.resolve("workspace"))) { assertEquals(0,files.count()); }
    return Map.of("original",original,"replacement",replacement,"preparationPosts",preparations.get());
  }

  private HttpResponse<String> send(String route,boolean authorized) throws Exception {
    var request=HttpRequest.newBuilder(URI.create(workerOrigin+route)).timeout(Duration.ofSeconds(10)).GET();
    if(authorized) request.header("X-Gewu-Worker-Control-Authorization","Bearer "+controlToken);
    return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
  }

  @Override public void close() {
    releaseWithheldReady();
    proxy.stop(0);
    if (proxyExecutor!=null) proxyExecutor.shutdownNow();
  }
}
