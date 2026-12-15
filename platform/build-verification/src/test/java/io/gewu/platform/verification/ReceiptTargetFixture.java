package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.*;
import static org.junit.jupiter.api.Assertions.*;

import java.net.http.HttpClient;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 用独立 JVM 和原持久目录验证目标重启与查询，故障只涉及本用例拥有的进程。 */
final class ReceiptTargetFixture {
  private static final String TARGET_ID="isolated-sample-target";
  private final Path settings;
  private final Path store;
  private final Path evidence;
  private final String origin;
  private final String token=UUID.randomUUID().toString();
  private final HttpClient http;
  private final List<Process> owned;
  private Process target;

  ReceiptTargetFixture(HttpClient http,Path root,Path evidence,List<Process> owned) throws Exception {
    int port=Boolean.getBoolean("t07.continuous") ? PeriodApplicationsIT.continuousPort() : port();
    this.http=http;
    this.evidence=evidence;
    this.owned=owned;
    origin="http://127.0.0.1:"+port;
    store=Files.createDirectory(root.resolve("effect-target-store"));
    var props=new Properties();
    props.setProperty("target-id",TARGET_ID);
    props.setProperty("port",Integer.toString(port));
    props.setProperty("token",token);
    props.setProperty("store",store.toString());
    if (Boolean.getBoolean("wp06.deliveryUnqueryable") || Boolean.getBoolean("t05.time-delivery-no-lookup")) {
      props.setProperty("unqueryable", "true");
    }
    settings=save(root.resolve("effect-target-private.properties"),props);
    start();
  }

  void configure(Properties control) {
    control.setProperty("delivery.origin",origin);
    control.setProperty("delivery.target-id",TARGET_ID);
    control.setProperty("delivery.token",token);
    control.setProperty("delivery.timeout-millis", Boolean.getBoolean("wp17.kafka-hold-target-receipt") ? "60000" : "2500");
  }

  long pid() { return target.pid(); }

  void holdFirstReceipt() throws Exception { Files.createFile(store.resolve("hold-first-receipt")); }

  boolean firstReceiptHeld() { return Files.exists(store.resolve("first-receipt-held")); }

  void releaseFirstReceipt() throws Exception { Files.deleteIfExists(store.resolve("hold-first-receipt")); }

  void stopForFailure() throws Exception {
    target.destroyForcibly();
    assertTrue(target.waitFor(10,TimeUnit.SECONDS));
  }

  void start() throws Exception {
    String java=Path.of(System.getProperty("java.home"),"bin/java.exe").toString();
    String cp=Path.of(ReceiptTargetProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    target=new ProcessBuilder(java,"-cp",cp,ReceiptTargetProcess.class.getName(),settings.toString())
        .redirectErrorStream(true).redirectOutput(evidence.resolve("receipt-target-"+UUID.randomUUID()+".log").toFile()).start();
    owned.add(target);
    awaitHttp(http,origin,target);
  }

  String applied(String effectId) throws Exception { return Files.readString(store.resolve(effectId+".effect")); }

  long appliedEffects() throws Exception {
    try (var paths=Files.list(store)) { return paths.filter(path -> path.toString().endsWith(".effect")).count(); }
  }

  List<String> puts() throws Exception {
    var audit=store.resolve("put-requests.log");
    return Files.exists(audit) ? Files.readAllLines(audit) : List.of();
  }

  List<String> rejectedQueries() throws Exception {
    var audit=store.resolve("query-requests.log");
    return Files.exists(audit) ? Files.readAllLines(audit) : List.of();
  }

  List<String> queries() throws Exception {
    var audit = store.resolve("lookup-requests.log");
    return Files.exists(audit) ? Files.readAllLines(audit) : List.of();
  }
}
