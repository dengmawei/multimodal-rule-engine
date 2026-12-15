package io.gewu.platform.verification;

import static io.gewu.platform.verification.PreviewApplicationsIT.port;
import static io.gewu.platform.verification.PreviewApplicationsIT.save;
import static io.gewu.platform.verification.PreviewApplicationsIT.stop;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;
import tools.jackson.databind.json.JsonMapper;

/** 独立验收索引。进程重启后从本轮私有文件读回同一投影事实。 */
public final class RunAuditIndexFixture {
  // 仅本轮生成证书的测试口令。证书、信任库及私钥均在验收私有目录。
  private static final String FIXTURE_PASSWORD="local-audit-fixture";
  private final Path root;
  private final Path ledger;
  private final Path attempts;
  private final Path evidence;
  private final HttpClient http;
  private final HttpClient readiness;
  private final boolean tls;
  private final List<Process> children;
  private final URI origin;
  private final String token=UUID.randomUUID().toString();
  private Process process;

  RunAuditIndexFixture(HttpClient http,Path workspace,Path evidence,String space,List<Process> children) throws Exception {
    this.http=http;
    this.evidence=evidence;
    this.children=children;
    tls=Boolean.getBoolean("wp08.auditProjectionTls");
    root=Files.createDirectory(workspace.resolve("run-audit-index"));
    ledger=Files.createDirectory(root.resolve("events"));
    attempts=Files.createFile(root.resolve("attempts.log"));
    int targetPort=port();
    origin=URI.create((tls ? "https" : "http")+"://127.0.0.1:"+targetPort);
    var config=new Properties();
    config.setProperty("port",Integer.toString(targetPort));
    config.setProperty("token",token);
    config.setProperty("space",space);
    config.setProperty("tls",Boolean.toString(tls));
    save(root.resolve("context.properties"),config);
    readiness=tls ? trustedClient() : http;
  }

  boolean tlsEnabled() { return tls; }

  List<String> trustOptions() {
    return List.of("-Djavax.net.ssl.trustStore="+root.resolve("trust.p12"),"-Djavax.net.ssl.trustStoreType=PKCS12",
        "-Djavax.net.ssl.trustStorePassword="+FIXTURE_PASSWORD);
  }

  void verifyUntrustedClient() {
    var check=HttpRequest.newBuilder(origin.resolve("/ready")).timeout(Duration.ofSeconds(3)).GET().build();
    assertThrows(SSLHandshakeException.class,() -> http.send(check,HttpResponse.BodyHandlers.discarding()));
  }

  List<String> negotiatedProtocols() throws Exception {
    return Files.readAllLines(root.resolve("negotiated-protocols.log")).stream().distinct().sorted().toList();
  }

  private HttpClient trustedClient() throws Exception {
    keytool("-genkeypair","-alias","index","-keyalg","RSA","-keysize","2048","-validity","1",
        "-dname","CN=fixture-audit-index","-ext","SAN=ip:127.0.0.1","-ext","EKU=serverAuth",
        "-keystore",root.resolve("server.p12").toString());
    keytool("-exportcert","-alias","index","-keystore",root.resolve("server.p12").toString(),
        "-file",root.resolve("fixture-index.cer").toString());
    keytool("-importcert","-noprompt","-alias","index","-keystore",root.resolve("trust.p12").toString(),
        "-file",root.resolve("fixture-index.cer").toString());
    var trust=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(readKeyStore(root.resolve("trust.p12")));
    var context=SSLContext.getInstance("TLS");
    context.init(null,trust.getTrustManagers(),null);
    return HttpClient.newBuilder().sslContext(context).connectTimeout(Duration.ofSeconds(2)).build();
  }

  private void keytool(String... arguments) throws Exception {
    var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","keytool.exe").toString()));
    command.addAll(Arrays.asList(arguments));
    command.addAll(List.of("-storetype","PKCS12","-storepass:env","GEWU_AUDIT_FIXTURE_PASSWORD"));
    var builder=new ProcessBuilder(command).redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(root.resolve("keytool.log").toFile()));
    builder.environment().put("GEWU_AUDIT_FIXTURE_PASSWORD",FIXTURE_PASSWORD);
    var child=builder.start();
    children.add(child);
    assertTrue(child.waitFor(15,TimeUnit.SECONDS),"test certificate preparation timed out");
    assertEquals(0,child.exitValue(),"test certificate preparation failed");
  }

  private static KeyStore readKeyStore(Path path) throws Exception {
    var store=KeyStore.getInstance("PKCS12");
    try (var input=Files.newInputStream(path)) { store.load(input,FIXTURE_PASSWORD.toCharArray()); }
    return store;
  }

  void configure(Properties settings,String space) {
    settings.setProperty("audit.projection.origin",origin.toString());
    settings.setProperty("audit.projection.token",token);
    settings.setProperty("audit.projection.space-id",space);
    settings.setProperty("audit.projection.retry-millis","700");
    settings.setProperty("audit.projection.poll-millis","200");
  }

  void start() throws Exception {
    assertTrue(process==null || !process.isAlive(),"audit index already running");
    var java=Path.of(System.getProperty("java.home"),"bin","java.exe");
    var classPath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
    process=new ProcessBuilder(java.toString(),"-cp",classPath,IndexProcess.class.getName(),root.toString())
        .redirectErrorStream(true).redirectOutput(evidence.resolve("audit-index-"+UUID.randomUUID()+".log").toFile()).start();
    children.add(process);
    long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
    while (System.nanoTime()<deadline) {
      assertTrue(process.isAlive(),"audit index exited before listen");
      try {
        var check=HttpRequest.newBuilder(origin.resolve("/ready")).timeout(Duration.ofSeconds(1)).GET().build();
        if (readiness.send(check,HttpResponse.BodyHandlers.discarding()).statusCode()==204) return;
      } catch (java.io.IOException waiting) { /* 等待本轮进程绑定端口。 */ }
      Thread.sleep(50);
    }
    fail("audit index was not ready");
  }

  long pid() { return process.pid(); }
  void stopForRestart() throws Exception { stop(process); }
  void persistWithoutConfirmation() throws Exception { Files.createFile(root.resolve("persist-without-confirmation")); }
  void confirmDelivery() throws Exception { Files.createFile(root.resolve("confirm")); }
  List<String> attempts() throws Exception { return Files.readAllLines(attempts); }
  boolean indexed(String event) { return Files.isRegularFile(ledger.resolve(event+".json")); }
  long count() throws Exception { try (var files=Files.list(ledger)) { return files.count(); } }

  public static final class IndexProcess {
    public static void main(String[] args) throws Exception {
      Path root=Path.of(args[0]);
      var settings=new Properties();
      try (var reader=Files.newBufferedReader(root.resolve("context.properties"))) { settings.load(reader); }
      String bearer="Bearer "+settings.getProperty("token");
      String space=settings.getProperty("space");
      var json=JsonMapper.builder().build();
      var address=new InetSocketAddress("127.0.0.1",Integer.parseInt(settings.getProperty("port")));
      var server=Boolean.parseBoolean(settings.getProperty("tls")) ? createTls(address,root) : HttpServer.create(address,0);
      server.createContext("/ready",exchange -> {
        try (exchange) { exchange.sendResponseHeaders(204,-1); }
      });
      server.createContext("/audit-events/",exchange -> {
        try (exchange) {
          if (!"PUT".equals(exchange.getRequestMethod()) || !bearer.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.sendResponseHeaders(403,-1);
            return;
          }
          byte[] body=exchange.getRequestBody().readNBytes(16_385);
          if (body.length>16_384) { exchange.sendResponseHeaders(413,-1); return; }
          var event=json.readTree(body);
          String id=event.path("eventId").asText();
          if (!id.matches("[0-9a-f-]{36}") || !exchange.getRequestURI().getPath().equals("/audit-events/"+id)) {
            exchange.sendResponseHeaders(400,-1);
            return;
          }
          Path attempts=root.resolve("attempts.log");
          if (!space.equals(event.path("spaceId").asText())) {
            Files.writeString(attempts,"OUTSIDE_SCOPE\n",StandardOpenOption.APPEND);
            exchange.sendResponseHeaders(403,-1);
            return;
          }
          if (exchange instanceof HttpsExchange secured) {
            Files.writeString(root.resolve("negotiated-protocols.log"),secured.getSSLSession().getProtocol()+"\n",
                StandardOpenOption.CREATE,StandardOpenOption.APPEND);
          }
          boolean confirm=Files.exists(root.resolve("confirm"));
          if (!confirm && !Files.exists(root.resolve("persist-without-confirmation"))) {
            Files.writeString(attempts,"UNAVAILABLE "+id+"\n",StandardOpenOption.APPEND);
            exchange.sendResponseHeaders(503,-1);
            return;
          }
          Path material=root.resolve("events").resolve(id+".json");
          if (Files.exists(material)) {
            if (!Arrays.equals(body,Files.readAllBytes(material))) {
              exchange.sendResponseHeaders(409,-1);
              return;
            }
          } else {
            // 索引按事件身份持久落盘。进程重启后只认可同一身份、同一载荷。
            try (var channel=FileChannel.open(material,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
              var bytes=ByteBuffer.wrap(body);
              while (bytes.hasRemaining()) channel.write(bytes);
              channel.force(true);
            }
          }
          Files.writeString(attempts,(confirm ? "CONFIRMED " : "ACK_LOST ")+id+"\n",StandardOpenOption.APPEND);
          if (confirm) exchange.getResponseHeaders().set("X-Gewu-Audit-Event-Id",id);
          exchange.sendResponseHeaders(204,-1);
        }
      });
      server.start();
    }

    private static HttpsServer createTls(InetSocketAddress address,Path root) throws Exception {
      var keys=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keys.init(readKeyStore(root.resolve("server.p12")),FIXTURE_PASSWORD.toCharArray());
      var context=SSLContext.getInstance("TLS");
      context.init(keys.getKeyManagers(),null,null);
      var server=HttpsServer.create(address,0);
      server.setHttpsConfigurator(new HttpsConfigurator(context));
      return server;
    }
  }
}
