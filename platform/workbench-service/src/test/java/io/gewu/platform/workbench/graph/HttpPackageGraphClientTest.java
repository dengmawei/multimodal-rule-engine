package io.gewu.platform.workbench.graph;

import com.sun.net.httpserver.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.json.TransportJsonCodec;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpPackageGraphClientTest {
  private static final String BEARER = "Bearer " + "u".repeat(32);
  private static final String SERVICE = "s".repeat(32);
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private final GraphSaveIntent intent = new GraphSaveIntent("operation","tenant","org","space","user","holder",
      "save","graph","0",DIGEST,"PREPARING",null,"title","{}","{}","{}","PARTIAL",Long.MAX_VALUE);
  private final GraphSaveReference reference = new GraphSaveReference("operation",DIGEST,"ref","request",DIGEST,
      "example.temperature",9007199254740993L,"NEW","PLANNED",null,null,null);
  private final AtomicReference<Response> reply = new AtomicReference<>();
  private final AtomicReference<Observed> observed = new AtomicReference<>();
  private HttpServer server;
  private HttpPackageGraphClient client;

  record Response(int status, String type, byte[] body) {}
  record Observed(String path, String method, String user, String service, String body) {}

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/",this::respond);
    server.start();
    var settings = new Properties();
    settings.setProperty("package-service-url","http://127.0.0.1:" + server.getAddress().getPort());
    client = new HttpPackageGraphClient(new PackageServiceLocator(settings,null),"holder",SERVICE,Duration.ofSeconds(3));
  }
  @AfterEach void stop() { server.stop(0); }

  private void respond(HttpExchange exchange) throws IOException {
    try (exchange) {
      var headers = exchange.getRequestHeaders();
      observed.set(new Observed(exchange.getRequestURI().toString(),exchange.getRequestMethod(),headers.getFirst("Authorization"),
          headers.getFirst("X-Gewu-Service-Authorization"),new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8)));
      var response = reply.get();
      exchange.getResponseHeaders().set("Content-Type",response.type());
      if (response.status()==307) exchange.getResponseHeaders().set("Location","/redirect-target");
      exchange.sendResponseHeaders(response.status(),response.body().length);
      exchange.getResponseBody().write(response.body());
    }
  }
  private void json(int status,String body) { reply.set(new Response(status,"application/json",body.getBytes(StandardCharsets.UTF_8))); }
  private String receipt(String id) {
    return """
        {"referenceId":"%s","spaceId":"space","graphId":"graph","packageDigest":"%s",
         "operatorType":"example.temperature","catalogGeneration":"9007199254740993","catalogOperationId":"install",
         "sourceOperationId":"source","validationAttemptId":"attempt","state":"ACTIVE"}
        """.formatted(id,DIGEST);
  }
  @Test void delegatedAcquireAndServiceOnlyReadCloseUseTheExactReference() {
    json(200,"""
        {"tenantId":"tenant","orgId":"org","spaceId":"space","actorId":"user","serviceActor":"holder",
         "validUntilMillis":"9223372036854775807","writable":true}
        """);
    assertTrue(client.authorize(BEARER,"space").writable());
    assertEquals(BEARER,observed.get().user());
    json(201,receipt("ref"));
    var proof = client.acquire(BEARER,intent,reference);
    assertEquals(reference.generation(),proof.generation());
    assertEquals("Bearer " + SERVICE,observed.get().service());
    assertTrue(observed.get().body().contains("\"expectedGeneration\":\"9007199254740993\""));
    assertTrue(observed.get().body().contains("\"requestId\":\"request\""));
    json(200,receipt("ref"));
    assertEquals(proof,client.get(intent,reference));
    assertNull(observed.get().user());
    assertEquals("/api/packages/spaces/space/graph-references/ref",observed.get().path());
    json(200,"{\"referenceId\":\"ref\",\"state\":\"RELEASED\"}");
    var aborting = new GraphSaveIntent("operation","tenant","org","space","user","holder",
        "save","graph","0",DIGEST,"ABORTING","CANCELLED","title","{}","{}","{}","PARTIAL",Long.MAX_VALUE);
    assertEquals("RELEASED",client.close(aborting,reference).state());
    assertNull(observed.get().user());
    assertEquals("/api/packages/spaces/space/graph-references/ref/close",observed.get().path());
  }
  @Test void onlyAnAuthoritativeNotFoundDiagnosticMeansAbsence() {
    reply.set(new Response(404,"text/html","not found".getBytes(StandardCharsets.UTF_8)));
    assertEquals("PACKAGE_RESULT_UNKNOWN",assertThrows(GraphException.class,()->client.get(intent,reference)).code());
    json(404,new TransportJsonCodec().write(new Diagnostic("GRAPH_REFERENCE_NOT_FOUND",Diagnostic.Severity.ERROR,
        Diagnostic.Phase.CONTRACT,new Diagnostic.Location(null,null,null),"missing",null,false,null)));
    assertNull(client.get(intent,reference));
  }
  @Test void mismatchesOverflowMalformedUtf8AndRedirectCannotBecomeProof() {
    json(200,receipt("wrong"));
    assertEquals("GRAPH_REFERENCE_PROOF_MISMATCH",assertThrows(GraphException.class,()->client.get(intent,reference)).code());
    json(200,receipt("ref").replace("\"state\":\"ACTIVE\"","\"state\":\"ACTIVE\",\"state\":\"ACTIVE\""));
    assertEquals("PACKAGE_PROTOCOL_INVALID",assertThrows(GraphException.class,()->client.get(intent,reference)).code());
    reply.set(new Response(200,"application/json",new byte[65537]));
    assertEquals("PACKAGE_RESULT_UNKNOWN",assertThrows(GraphException.class,()->client.get(intent,reference)).code());
    reply.set(new Response(200,"application/json",new byte[]{(byte)0xc3,0x28}));
    assertEquals("PACKAGE_PROTOCOL_INVALID",assertThrows(GraphException.class,()->client.get(intent,reference)).code());
    json(307,"{}");
    assertEquals("PACKAGE_RESULT_UNKNOWN",assertThrows(GraphException.class,()->client.get(intent,reference)).code());
    assertTrue(observed.get().path().endsWith("/ref"));
  }
}
