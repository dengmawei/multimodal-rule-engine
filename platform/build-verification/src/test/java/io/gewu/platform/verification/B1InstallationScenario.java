package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.InstallContracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;

/** Acceptance driver only: every business mutation goes through real workbench/package HTTP. */
final class B1InstallationScenario {
  private final Path root, evidence, connections;
  private final String tenant = "t05-b1-test-tenant", org, space;
  private final String actor, delegate = "b1-workbench";
  private final String userToken,serviceToken;
  private final String request = UUID.randomUUID().toString();
  private final byte[] bytes;
  private final PackageDigest digest;
  private final Set<String> expectedCatalogDigests;
  private final TransportJsonCodec codec = new TransportJsonCodec();
  private final tools.jackson.databind.json.JsonMapper json =
      tools.jackson.databind.json.JsonMapper.builder().build();
  private boolean responsibilityPossible, settled;
  private String operation, source, attempt, reportId;

  B1InstallationScenario(Path root, Path evidence, String suffix) throws Exception {
    this(root,evidence,suffix,fixture());
  }

  /** Additional declared profiles use the identical real upload/installation driver. */
  B1InstallationScenario(Path root, Path evidence, String suffix, byte[] fixture) throws Exception {
    this.root = root;
    this.evidence = evidence;
    actor="b1-user";
    userToken="isolated-b1-user-"+UUID.randomUUID();
    serviceToken="isolated-b1-service-"+UUID.randomUUID();
    connections =
        Path.of(Objects.requireNonNull(System.getProperty("t02.connections"))).toAbsolutePath();
    org = "b1-" + suffix;
    // Existing one-organization/one-space wire identity, not a new tenant model.
    String tuple = tenant.length() + ":" + tenant + org.length() + ":" + org;
    space = "space-" + hash(tuple);
    bytes = fixture.clone();
    digest = PackageDigest.ofBytes(bytes);
    expectedCatalogDigests=Set.of(digest.value());
    var identities = new Properties();
    identities.setProperty("mode", "ISOLATED_TEST");
    identities.setProperty("accounts", actor + "," + delegate);
    identity(identities, actor, userToken, false, "UPLOAD,READ,MANAGE");
    identity(identities, delegate, serviceToken, true, "DELEGATE");
    save(root.resolve("identities.properties"), identities);
    Files.writeString(root.resolve("trust.txt"), space + " " + digest.value());
    Path workspace = Files.createDirectory(root.resolve("host"));
    var runtime = new Properties();
    runtime.setProperty("host.id", "b1-host-" + suffix);
    runtime.setProperty("workspace.id", "b1-workspace");
    runtime.setProperty("workspace.directory", workspace.toString());
    runtime.setProperty("trust.file", root.resolve("trust.txt").toString());
    runtime.setProperty("service.actor", "b1-coordinator");
    runtime.setProperty(
        "runtime.java", Path.of(System.getProperty("java.home"), "bin/java.exe").toString());
    for (String module : List.of("plugin-verifier", "contracts", "operator-sdk")) {
      String key =
          switch (module) {
            case "plugin-verifier" -> "verifier";
            case "operator-sdk" -> "sdk";
            default -> "contracts";
          };
      Path jar = System.getProperty("verification.service-artifacts") == null
          ? SourcePolicy.root().resolve(module + "/target/" + module + "-0.1.0-SNAPSHOT.jar")
          : fixedRuntimeMaterial(root,module);
      assertTrue(Files.isRegularFile(jar), "plain runtime artifact required");
      runtime.setProperty("runtime." + key, jar.toString());
    }
    save(root.resolve("runtime.properties"), runtime);
  }

  /** 校验器子进程与被测包服务使用同批字节。独立测试目录持有副本，另一次构建不能替换它。 */
  static synchronized Path fixedRuntimeMaterial(Path root,String artifact) throws Exception {
    var archive = PreviewApplicationsIT.serviceArtifact("package-service");
    var directory = Files.createDirectories(root.resolve("fixed-runtime-libraries"));
    var target = directory.resolve(artifact + ".jar");
    String requiredClass = switch (artifact) {
      // 包服务同时装载 Jackson 2 和 3。Planner 的公共 JSON 编解码使用 tools.jackson。
      case "jackson-core" -> "tools/jackson/core/JsonParser.class";
      case "jackson-databind" -> "tools/jackson/databind/ObjectMapper.class";
      case "jackson-annotations","contract-json","contracts","operator-sdk","plugin-verifier" -> null;
      default -> throw new IllegalArgumentException("未知的验证运行材料 " + artifact);
    };
    try (var jar = new java.util.zip.ZipFile(archive.toFile())) {
      var candidates = jar.stream().filter(e -> e.getName().matches(
          "BOOT-INF/lib/" + artifact + "-[0-9][^/]*\\.jar")).toList();
      var matches = new ArrayList<byte[]>();
      for (var entry : candidates) {
        byte[] bytes;
        try (var input = jar.getInputStream(entry)) { bytes = input.readAllBytes(); }
        if (requiredClass == null || containsClass(bytes,requiredClass)) matches.add(bytes);
      }
      assertEquals(1,matches.size(),() -> archive + " 必须提供唯一的 " + artifact);
      var material = matches.get(0);
      if (Files.exists(target)) assertArrayEquals(material,Files.readAllBytes(target),"夹具运行材料已被替换");
      else Files.write(target,material,StandardOpenOption.CREATE_NEW);
    }
    return target;
  }

  private static boolean containsClass(byte[] archive,String classPath) throws java.io.IOException {
    try (var entries = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(archive))) {
      for (var entry = entries.getNextEntry(); entry != null; entry = entries.getNextEntry())
        if (entry.getName().equals(classPath)) return true;
    }
    return false;
  }

  private B1InstallationScenario(B1InstallationScenario original, Path evidence, byte[] fixture, String peerOrg,
      Set<String> priorCatalogDigests) {
    root=original.root;
    this.evidence=evidence;
    connections=original.connections;
    org=peerOrg==null ? original.org : peerOrg;
    space=peerOrg==null ? original.space : "space-"+hash(tenant.length()+":"+tenant+org.length()+":"+org);
    actor=peerOrg==null ? original.actor : "b1-peer-user";
    userToken=peerOrg==null ? original.userToken : "isolated-b1-peer-"+UUID.randomUUID();
    serviceToken=original.serviceToken;
    bytes=fixture.clone();
    digest=PackageDigest.ofBytes(bytes);
    var catalog = new HashSet<>(priorCatalogDigests);
    catalog.add(digest.value());
    expectedCatalogDigests = Set.copyOf(catalog);
  }

  B1InstallationScenario trustReplacement(Path evidence,byte[] fixture) throws Exception {
    return trustReplacement(evidence, fixture, Set.of(digest.value()));
  }

  B1InstallationScenario trustReplacement(Path evidence, byte[] fixture, Set<String> priorCatalogDigests) throws Exception {
    var replacement = new B1InstallationScenario(this, evidence, fixture, null, priorCatalogDigests);
    // 先在本次隔离启动配置中准入精确摘要，真正安装在原运行开始之后。
    Files.writeString(root.resolve("trust.txt"),"\n"+space+" "+replacement.digest(),StandardOpenOption.APPEND);
    return replacement;
  }

  B1InstallationScenario isolatePeer(Path evidence,String suffix,List<String> sharedServices) throws Exception {
    var peer=new B1InstallationScenario(this,evidence,bytes,"peer-"+suffix,Set.of());
    var file=root.resolve("identities.properties");
    var identities=new Properties();
    try (var reader=Files.newBufferedReader(file)) { identities.load(reader); }
    peer.identity(identities,peer.actor,peer.userToken,false,"UPLOAD,READ,MANAGE,GRAPH_WRITE,RUN_START,SAMPLE_RESULT_READ");
    identities.setProperty("accounts",identities.getProperty("accounts")+","+peer.actor);
    // 用户只获各自组织权限。共享服务账号按原权限在第二个测试组织显式委托。
    for (String service : sharedServices) {
      String prefix="account."+service+".";
      assertEquals("true",identities.getProperty(prefix+"service"));
      assertEquals("1",identities.getProperty(prefix+"grantCount"));
      identities.setProperty(prefix+"grantCount","2");
      identities.setProperty(prefix+"grant.1.tenant",peer.tenant);
      identities.setProperty(prefix+"grant.1.org",peer.org);
      identities.setProperty(prefix+"grant.1.permissions",identities.getProperty(prefix+"grant.0.permissions"));
    }
    save(file,identities);
    Files.writeString(root.resolve("trust.txt"),"\n"+peer.space()+" "+peer.digest(),StandardOpenOption.APPEND);
    return peer;
  }

  String serviceToken() {
    return serviceToken;
  }
  String userToken() { return userToken; }
  String tenant() { return tenant; }
  String org() { return org; }
  String actor() { return actor; }

  String serviceActor() { return delegate; }
  String space() { return space; }
  String digest() { return digest.value(); }

  /** 仅为当前唯一测试主体显式开启图编辑，不改动其他验收/环境的身份权限。 */
  void enableGraphEditing() throws Exception {
    var identities = new Properties();
    try (var reader = Files.newBufferedReader(root.resolve("identities.properties"))) { identities.load(reader); }
    identities.setProperty("account." + actor + ".grant.0.permissions", "UPLOAD,READ,MANAGE,GRAPH_WRITE");
    save(root.resolve("identities.properties"), identities);
  }

  /** 只为真实隔离验收增加 READ 主体；在服务启动前写私有身份文件，不改生产权限。 */
  String addReadOnlyAccount() throws Exception {
    return addAccount("b1-reader",false,"READ");
  }

  /** 浏览器换空间使用单独的双空间只读主体。原有两个组织的用户继续互相拒绝。 */
  String addSharedReader(B1InstallationScenario peer) throws Exception {
    var file = root.resolve("identities.properties");
    var identities = new Properties();
    try (var reader = Files.newBufferedReader(file)) { identities.load(reader); }
    String account = "workbench-reader";
    String token = "isolated-account-" + UUID.randomUUID();
    identities.setProperty("accounts", identities.getProperty("accounts") + "," + account);
    identity(identities, account, token, false, "READ");
    String prefix = "account." + account + ".";
    identities.setProperty(prefix + "grantCount", "2");
    identities.setProperty(prefix + "grant.1.tenant", peer.tenant);
    identities.setProperty(prefix + "grant.1.org", peer.org);
    identities.setProperty(prefix + "grant.1.permissions", "READ");
    save(file, identities);
    return token;
  }

  void revokePeerRead() throws Exception {
    var file = root.resolve("identities.properties");
    var identities = new Properties();
    try (var reader = Files.newBufferedReader(file)) { identities.load(reader); }
    String prefix = "account.workbench-reader.";
    assertEquals("2", identities.getProperty(prefix + "grantCount"));
    identities.setProperty(prefix + "grantCount", "1");
    for (String key : List.of("tenant", "org", "permissions")) identities.remove(prefix + "grant.1." + key);
    save(file, identities);
  }

  void enableRunControl() throws Exception {
    var identities = new Properties();
    try (var reader = Files.newBufferedReader(root.resolve("identities.properties"))) { identities.load(reader); }
    identities.setProperty("account." + actor + ".grant.0.permissions", "UPLOAD,READ,MANAGE,GRAPH_WRITE,RUN_START,SAMPLE_RESULT_READ");
    identities.setProperty("account." + delegate + ".grant.0.permissions", "DELEGATE,RUN_CONTROL");
    save(root.resolve("identities.properties"), identities);
  }

  void enableRunObservation() throws Exception {
    var file = root.resolve("identities.properties");
    var identities = new Properties();
    try (var reader = Files.newBufferedReader(file)) { identities.load(reader); }
    var key = "account." + actor + ".grant.0.permissions";
    identities.setProperty(key, identities.getProperty(key) + ",RUN_VIEW");
    save(file, identities);
  }

  void enableDebug() throws Exception {
    var file = root.resolve("identities.properties");
    var identities = new Properties();
    try (var reader = Files.newBufferedReader(file)) { identities.load(reader); }
    var key = "account." + actor + ".grant.0.permissions";
    identities.setProperty(key, identities.getProperty(key) + ",DEBUG_RUN");
    save(file, identities);
  }

  String addAccount(String id,boolean service,String permissions) throws Exception {
    String token="isolated-account-"+UUID.randomUUID();var identities=new Properties();
    try(var reader=Files.newBufferedReader(root.resolve("identities.properties"))){identities.load(reader);}
    identities.setProperty("accounts",identities.getProperty("accounts")+","+id);
    identity(identities,id,token,service,permissions);save(root.resolve("identities.properties"),identities);return token;
  }

  private static byte[] fixture() throws Exception {
    byte[] bytes=Files.readAllBytes(SourcePolicy.root().resolve("package-service/target/t05-b1-package.zip"));
    assertEquals(Files.readString(SourcePolicy.root().resolve("package-service/target/t05-b1-package.sha256")),PackageDigest.ofBytes(bytes).value());
    return bytes;
  }

  static byte[] requireCapability(byte[] original,String capability) throws Exception {
    var archive=new java.io.ByteArrayOutputStream();
    try (var input=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(original));
         var output=new java.util.zip.ZipOutputStream(archive)) {
      for (var entry=input.getNextEntry(); entry!=null; entry=input.getNextEntry()) {
        output.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
        if (entry.getName().equals("manifest.json")) {
          var json=tools.jackson.databind.json.JsonMapper.builder().build();
          var manifest=(tools.jackson.databind.node.ObjectNode)json.readTree(input.readAllBytes());
          ((tools.jackson.databind.node.ArrayNode)manifest.required("requiredCapabilities")).add(capability);
          output.write(json.writeValueAsBytes(manifest));
        } else input.transferTo(output);
        output.closeEntry();
      }
    }
    byte[] changed=archive.toByteArray();
    assertNotEquals(PackageDigest.ofBytes(original),PackageDigest.ofBytes(changed));
    return changed;
  }

  boolean mayRemovePrivateRoot() {
    return !responsibilityPossible || settled;
  }

  void configure(Properties settings) {
    settings.setProperty("gewu.t02.enabled", "true");
    settings.setProperty("gewu.t05.enabled", "true");
    settings.setProperty("gewu.t02.connections-file", connections.toString());
    settings.setProperty(
        "gewu.t02.identity-file", root.resolve("identities.properties").toString());
    settings.setProperty("gewu.t02.temp-directory", root.resolve("uploads").toString());
    settings.setProperty("gewu.t05.runtime-file", root.resolve("runtime.properties").toString());
  }

  private void identity(
      Properties p, String id, String token, boolean service, String permissions) {
    String prefix = "account." + id + ".";
    p.setProperty(prefix + "service", Boolean.toString(service));
    p.setProperty(prefix + "tokenHash", hash(token));
    // 持续验收逐窗推进并跨进程恢复，凭据仅供独立测试空间，本地有效期覆盖长序列预算。
    var lifetime = Boolean.getBoolean("t07.continuous") ? Duration.ofHours(2) : Duration.ofMinutes(30);
    p.setProperty(prefix + "expiresAt", Instant.now().plus(lifetime).toString());
    p.setProperty(prefix + "grantCount", "1");
    p.setProperty(prefix + "grant.0.tenant", tenant);
    p.setProperty(prefix + "grant.0.org", org);
    p.setProperty(prefix + "grant.0.permissions", permissions);
  }

  void install(HttpClient client, String origin, Map<String, Object> facts) throws Exception {
    facts.put("tenant", tenant);
    facts.put("org", org);
    facts.put("space", space);
    facts.put("digest", digest.value());
    facts.put("installRequest", request);
    var upload =
        new UploadRequest(
            new RequestIdentity(
                new Identity(space),
                new Identity(actor),
                "PACKAGE_UPLOAD",
                new Identity(UUID.randomUUID().toString())),
            digest,
            (long) bytes.length);
    responsibilityPossible =
        true; // Also preserve private material when the first response is unknown.
    String uploadBody=codec.write(upload);
    var response = call(client, origin + "/api/t02/uploads", "POST", uploadBody);
    if (response.statusCode()==503 && "PERSISTENCE_RESULT_UNKNOWN".equals(json.readTree(response.body()).path("code").asText())) {
      // 只对前置接纳按完全相同的请求身份续办。上传、持久事实和后续业务断言仍须真实成功。
      facts.put("uploadAdmissionRetriedAfterUnknown",true);
      response=call(client,origin+"/api/t02/uploads","POST",uploadBody);
    }
    assertEquals(202, response.statusCode(), response.body());
    var accepted = codec.read(response.body(), UploadAccepted.class);
    source = accepted.operationId().value();
    facts.put("sourceOperation", source);
    var replayUpload = call(client, origin + "/api/t02/uploads", "POST", uploadBody);
    assertEquals(202, replayUpload.statusCode());
    assertEquals(accepted, codec.read(replayUpload.body(), UploadAccepted.class));
    String rawBase = origin + "/api/t02/spaces/" + space + "/operations/" + source;
    var content = callBytes(client, rawBase + "/content", "PUT", bytes);
    if (content.statusCode() == 503 && "OBJECT_RESULT_UNKNOWN".equals(json.readTree(content.body()).path("code").asText())) {
      // 写入结果未知时接续原上传责任。只有原包可核验且状态确认后，才进入安装。
      facts.put("uploadContentResultUnknown", true);
      content = call(client, rawBase, "GET", "");
      assertEquals(200, content.statusCode(), content.body());
      var queried = codec.read(content.body(), OperationSnapshot.class);
      facts.put("uploadStatusAfterUnknown", queried.status().name());
      if (queried.status() == OperationStatus.RUNNING) {
        content = call(client, rawBase + "/reconcile", "POST", "");
        facts.put("uploadReconciledOriginalOperation", true);
      }
    }
    assertEquals(200, content.statusCode(), content.body());
    var stored = codec.read(content.body(), OperationSnapshot.class);
    boolean awaitOriginalAdmission = Boolean.getBoolean("t05.fixture-reconcile-admission")
        || Boolean.getBoolean("t05.time-delivery-no-lookup");
    if (awaitOriginalAdmission && stored.status() == OperationStatus.RUNNING) {
      // 并发材料对账可暂时持有原操作。本夹具等待该事实收敛，安装前仍核实原材料已可靠接纳。
      long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
      do {
        Thread.sleep(500);
        var reconciled = call(client, rawBase + "/reconcile", "POST", "");
        if (reconciled.statusCode() == 503 && Set.of("OBJECT_RESULT_UNKNOWN", "PERSISTENCE_RESULT_UNKNOWN")
            .contains(json.readTree(reconciled.body()).path("code").asText())) {
          continue;
        }
        assertEquals(200, reconciled.statusCode(), reconciled.body());
        stored = codec.read(reconciled.body(), OperationSnapshot.class);
      } while (stored.status() == OperationStatus.RUNNING && System.nanoTime() < deadline);
      facts.put("uploadOriginalOperationSettlement", stored.status().name());
    }
    assertEquals(source, stored.operationId().value());
    assertEquals(accepted.uploadId(), stored.uploadId());
    assertEquals(space, stored.spaceId().value());
    assertEquals(digest, stored.packageDigest());
    assertEquals(OperationStatus.SUCCEEDED, stored.status(), "original bytes have no durable receipt");
    // 不使用写入应答中的操作 ID。链路出错时只查询或重试精确的原请求。
    String installBody = installJson();
    String installUrl = origin + base() + "/installations";
    String lookupUrl = origin + base() + "/requests/" + request;
    var acceptedInstall = call(client, installUrl, "POST", installBody);
    var lookup = call(client, lookupUrl, "GET", "");
    if (Boolean.getBoolean("t06.browser") && acceptedInstall.statusCode() == 503) {
      facts.put("installationAcceptedResponseUnknown", true);
      if (lookup.statusCode() == 503) lookup = call(client, lookupUrl, "GET", "");
      if (lookup.statusCode() == 404) {
        acceptedInstall = call(client, installUrl, "POST", installBody);
        assertEquals(202, acceptedInstall.statusCode(), acceptedInstall.body());
        lookup = call(client, lookupUrl, "GET", "");
      }
    } else {
      assertEquals(202, acceptedInstall.statusCode(), acceptedInstall.body());
    }
    assertEquals(200, lookup.statusCode(), lookup.body());
    operation = codec.read(lookup.body(), OperationSnapshot.class).operationId().value();
    facts.put("installationOperation", operation);
    facts.put("discardedResponseRecoveredByRequest", true);
    long deadline = System.nanoTime() + Duration.ofSeconds(Long.getLong("t05.fixture-settlement-seconds", 45L)).toNanos();
    String resourceBody = null;
    do {
      var resources =
          call(client, origin + base() + "/installations/" + operation + "/resources", "GET", "");
      assertEquals(200, resources.statusCode(), resources.body());
      resourceBody = resources.body();
      if (json.readTree(resourceBody).path("resourcesReleased").asBoolean()) {
        settled = true;
        break;
      }
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    assertTrue(settled, "real validation/cleanup has not completed, operation=" + operation + ", resources=" + resourceBody);
    attempt = json.readTree(resourceBody).path("attemptId").asText();
    assertFalse(attempt.isBlank());
    facts.put("attempt", attempt);
    Files.writeString(evidence.resolve("installation-resources.json"), resourceBody);
    var reportResponse =
        call(client, origin + base() + "/installations/" + operation + "/report", "GET", "");
    assertEquals(200, reportResponse.statusCode(), reportResponse.body());
    var report = codec.read(reportResponse.body(), InstallReport.class);
    assertEquals(digest, report.packageDigest());
    assertTrue(report.checks().stream().noneMatch(c -> c.status() == CheckStatus.FAIL));
    assertTrue(
        report.checks().stream().anyMatch(c -> c.status() == CheckStatus.NOT_VERIFIED),
        "business execution must not be falsely promoted to verified");
    reportId = report.reportId().value();
    Files.writeString(evidence.resolve("installation-report.json"), reportResponse.body());
    var uses = call(client, rawBase + "/uses", "GET", "");
    assertEquals(200, uses.statusCode(), uses.body());
    Files.writeString(evidence.resolve("material-uses.json"), uses.body());
    verifyOriginal(client, origin, facts, "initial");
  }

  void verifyOriginal(HttpClient client, String origin, Map<String, Object> facts, String phase)
      throws Exception {
    var lookup = call(client, origin + base() + "/requests/" + request, "GET", "");
    assertEquals(200, lookup.statusCode(), lookup.body());
    var snapshot = codec.read(lookup.body(), OperationSnapshot.class);
    assertEquals(operation, snapshot.operationId().value());
    assertEquals(PackageState.AVAILABLE, snapshot.packageState());
    assertEquals(digest, snapshot.packageDigest());
    // Explicit user retry of the same request is idempotent; the proxy never retries writes itself.
    var retry = call(client, origin + base() + "/installations", "POST", installJson());
    assertEquals(202, retry.statusCode(), retry.body());
    assertEquals(snapshot, codec.read(retry.body(), OperationSnapshot.class));
    var catalog = call(client, origin + base() + "/catalog/" + digest.value(), "GET", "");
    assertEquals(200, catalog.statusCode(), catalog.body());
    assertEquals(snapshot, codec.read(catalog.body(), OperationSnapshot.class));
    var listing = call(client, origin + base() + "/catalog?limit=1", "GET", "");
    assertEquals(200, listing.statusCode(), listing.body());
    var listed = json.readTree(listing.body());
    assertEquals(1, listed.path("items").size());
    var visible = new HashSet<>(Set.of(listed.path("items").get(0).path("packageDigest").asText()));
    while (visible.size() < expectedCatalogDigests.size()) {
      String after=listed.path("nextAfter").asText();
      assertFalse(after.isBlank());
      var next=call(client,origin+base()+"/catalog?limit=1&after="+after,"GET","");
      assertEquals(200,next.statusCode(),next.body());
      listed=json.readTree(next.body());
      assertEquals(1,listed.path("items").size());
      assertTrue(visible.add(listed.path("items").get(0).path("packageDigest").asText()), "目录分页不得重复绑定");
    }
    assertEquals(expectedCatalogDigests,visible);
    assertTrue(listed.path("nextAfter").isNull());
    var descriptor =
        call(client, origin + base() + "/catalog/" + digest.value() + "/descriptor", "GET", "");
    assertEquals(200, descriptor.statusCode(), descriptor.body());
    assertEquals(
        17,
        new io.gewu.platform.json.ManifestJsonCodec()
            .read(descriptor.body())
            .compatibility()
            .javaRelease());
    var history =
        call(
            client,
            origin + base() + "/installations/" + operation + "/attempts?limit=1",
            "GET",
            "");
    assertEquals(200, history.statusCode(), history.body());
    var historyTree = json.readTree(history.body());
    assertEquals(attempt, historyTree.path("items").get(0).path("attemptId").asText());
    assertFalse(history.body().contains("directoryKey"));
    var historicalReport =
        call(
            client,
            origin + base() + "/installations/" + operation + "/attempts/" + attempt + "/report",
            "GET",
            "");
    assertEquals(200, historicalReport.statusCode(), historicalReport.body());
    assertEquals(
        reportId, codec.read(historicalReport.body(), InstallReport.class).reportId().value());
    var resources =
        call(client, origin + base() + "/installations/" + operation + "/resources", "GET", "");
    assertEquals(200, resources.statusCode());
    var tree = json.readTree(resources.body());
    assertEquals(attempt, tree.path("attemptId").asText());
    assertTrue(tree.path("resourcesReleased").asBoolean());
    var report =
        call(client, origin + base() + "/installations/" + operation + "/report", "GET", "");
    assertEquals(200, report.statusCode());
    assertEquals(reportId, codec.read(report.body(), InstallReport.class).reportId().value());
    Files.writeString(evidence.resolve(phase + "-snapshot.json"), lookup.body());
    facts.put(phase + "OriginalOperationAndAttempt", true);
  }

  void verifyPersistentFacts(Map<String, Object> facts) throws Exception {
    // 只查询正式业务已写下的事实。连接握手被中断时允许重连，查询和断言仍各执行一次。
    try (var c = PreviewApplicationsIT.evidenceConnection()) {
      c.setReadOnly(true);
      try (var query =
          c.prepareStatement(
              "SELECT attempt_id,outcome,resources_released FROM package_validation_attempt WHERE tenant_id=?"
                  + " AND org_id=? AND operation_id=?")) {
        bind(query, operation);
        try (var rows = query.executeQuery()) {
          assertTrue(rows.next());
          assertEquals(attempt, rows.getString(1));
          assertEquals("SUCCEEDED", rows.getString(2));
          assertTrue(rows.getBoolean(3));
          assertFalse(rows.next(), "retries/restarts must not create another attempt");
        }
      }
      var uses = new ArrayList<String>();
      try (var query =
          c.prepareStatement(
              "SELECT purpose FROM package_material_reference WHERE tenant_id=? AND org_id=? AND"
                  + " operation_id=? AND released=FALSE")) {
        bind(query, source);
        try (var rows = query.executeQuery()) {
          while (rows.next()) uses.add(rows.getString(1));
        }
      }
      assertEquals(List.of("CATALOG"), uses);
      facts.put("persistentActiveUses", uses);
      var audit = new ArrayList<Map<String, String>>();
      try (var query =
          c.prepareStatement(
              "SELECT event_type,actor_id,service_actor FROM package_operation_audit WHERE tenant_id=? AND"
                  + " org_id=? AND operation_id=? ORDER BY created_at,event_id")) {
        bind(query, operation);
        try (var rows = query.executeQuery()) {
          while (rows.next())
            audit.add(
                Map.of(
                    "event",
                    rows.getString(1),
                    "actor",
                    rows.getString(2),
                    "service",
                    Objects.toString(rows.getString(3), "")));
        }
      }
      for (String type :
          List.of(
              "INSTALL_ACCEPTED",
              "INSTALL_VALIDATING",
              "INSTALL_AVAILABLE",
              "INSTALL_VALIDATION_RESOURCES_RELEASED"))
        assertEquals(1, audit.stream().filter(e -> e.get("event").equals(type)).count(), type);
      assertTrue(
          audit.stream()
              .anyMatch(
                  e ->
                      e.get("event").equals("INSTALL_ACCEPTED")
                          && e.get("actor").equals(actor)
                          && e.get("service").equals(delegate)));
      Files.writeString(
          evidence.resolve("persistent-audit.json"),
          json.writerWithDefaultPrettyPrinter().writeValueAsString(audit));
      facts.put("singleAttemptAndAtomicAuditEvidence", true);
    }
  }

  private void bind(PreparedStatement query, String id) throws SQLException {
    query.setString(1, tenant);
    query.setString(2, org);
    query.setString(3, id);
  }

  private String base() {
    return "/api/t05/spaces/" + space;
  }

  private String installJson() {
    return "{\"requestId\":\""
        + request
        + "\",\"sourceOperationId\":\""
        + source
        + "\",\"packageDigest\":\""
        + digest.value()
        + "\"}";
  }

  private HttpRequest request(String url, String method, byte[] body) {
    return HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(25))
        .header("Authorization", "Bearer " + userToken)
        .header(
            "Content-Type",
            url.endsWith("/content") ? "application/octet-stream" : "application/json")
        .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
        .build();
  }

  private boolean retryUnknownReads;

  void allowRepeatOfUnknownReads() { retryUnknownReads = true; }

  HttpResponse<String> call(HttpClient client, String url, String method, String body)
      throws Exception {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    var reply = callBytes(client, url, method, bytes);
    for (int retry=0; retryUnknownReads && method.equals("GET") && reply.statusCode()==503 && retry<3; retry++) {
      if (!"PERSISTENCE_RESULT_UNKNOWN".equals(json.readTree(reply.body()).path("code").asText())) break;
      System.out.println("INTEGRATION_READ_RETRY original_query=PERSISTENCE_RESULT_UNKNOWN");
      Thread.sleep(300L*(retry+1));
      reply = callBytes(client, url, method, bytes);
    }
    return reply;
  }

  private HttpResponse<String> callBytes(HttpClient client, String url, String method, byte[] body)
      throws Exception {
    return client.send(request(url, method, body), HttpResponse.BodyHandlers.ofString());
  }

  private static String hash(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value().substring(7);
  }

  private static void save(Path file, Properties properties) throws Exception {
    try (var writer = Files.newBufferedWriter(file)) {
      properties.store(writer, "isolated acceptance fixture");
    }
  }
}
