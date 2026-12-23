package io.gewu.platform.control;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.asset.*;
import io.gewu.platform.asset.CatalogSync.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.control.api.CatalogSyncController;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.application.CatalogSynchronization.Route;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.*;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource.Origin;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class CatalogSynchronizationTest {
  private final AcquisitionService acquisition = mock(AcquisitionService.class);
  private final CatalogSync sync = mock(CatalogSync.class);
  private final String user = "Bearer " + "u".repeat(32);
  private final String peerToken = "p".repeat(32);
  private final Path samples = Path.of("../contract-json/src/test/resources/source-catalog/v1");
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();
  private final AtomicInteger calls = new AtomicInteger();
  private final Properties credentials = new Properties();
  private CatalogSynchronization service;
  private DataStreamContract local;
  private DataStreamContract hybrid;
  private AssetCatalog.Grant grant;
  private HttpServer server;
  private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  void configure() throws Exception {
    local = codec.readStream(Files.readString(samples.resolve("local/stream.json")));
    hybrid = codec.readStream(Files.readString(samples.resolve("hybrid/stream.json")));
    grant = new AssetCatalog.Grant(new ReadScope(local.ref().spaceId(), Set.of()), true, false);
    when(acquisition.access(anyString(), eq("plant-a"), anyBoolean())).thenReturn(grant);
    when(acquisition.inspect(grant, "local")).thenReturn(new Origin("local", "plantA",
        "AAAAAAAAAAAAAAAAAAAAAQ", List.of(0)));
    when(acquisition.inspect(grant, "remote")).thenReturn(new Origin("remote", "gateway",
        "BBBBBBBBBBBBBBBBBBBBBQ", List.of(0)));

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try (exchange) {
        int page = calls.incrementAndGet();
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        if (!("Bearer " + peerToken).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          exchange.sendResponseHeaders(403, -1);
          return;
        }
        var bytes = Files.readAllBytes(samples.resolve("hybrid/page-" + page + ".json"));
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    var peer = new ExternalCatalog(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
    credentials.setProperty("peer." + hybrid.ref().sourceInstanceId().value(), peerToken);
    credentials.setProperty("preview." + hybrid.ref().sourceInstanceId().value(), "s".repeat(32));
    service = new CatalogSynchronization(acquisition, sync, Map.of(
        "local", new Route("local", local, null, false),
        "remote", new Route("remote", hybrid, peer, true)), () -> credentials);
  }

  @AfterEach
  void close() {
    server.stop(0);
  }

  @Test
  void fileEndpointReturnsBoundStreamAndConfirmationRejectsSwappedDeclaration() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(new CatalogSyncController(service)).build();
    String base = "/api/control/spaces/plant-a/acquisition/catalog-sync";
    var review = new Review("plant-a", local.ref().sourceInstanceId().value(), "3", Method.CSV, false,
        List.of(new Change("D001", "inlet", "properties.inlet", "FLOAT64", "MPa", "设备", "入口", null, State.ADD)));
    when(sync.preview(eq(grant), eq(local), eq(Method.CSV), any())).thenReturn(review);
    mvc.perform(post(base + "/file").param("topic", "local").param("format", "CSV")
        .header("Authorization", user).contentType("application/octet-stream")
        .content(Files.readAllBytes(samples.resolve("local/catalog.csv"))))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.stream.ref.sourceInstanceId").value(local.ref().sourceInstanceId().value()))
        .andExpect(jsonPath("$.review.snapshotVersion").value("3"))
        .andExpect(jsonPath("$.review.rows[0].state").value("ADD"));

    mvc.perform(post(base + "/confirm").param("topic", "local").header("Authorization", user)
        .contentType("application/json").content("""
            {"snapshotVersion":"3","stream":%s,"devices":[]}
            """.formatted(codec.writeStream(hybrid))))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STREAM_REVISION_CONFLICT"));
    verify(sync, never()).confirm(any(), any(), any(), any(), any());
  }

  @Test
  void manualRegistrationCannotBypassReadOnlySource() {
    var kafka = mock(KafkaAcquisitionSource.class);
    var catalog = mock(AssetCatalog.class);
    var guarded = new AcquisitionService(hybrid.ref().spaceId(), mock(AcquisitionService.Authority.class),
        kafka, catalog, Set.of("remote"));
    assertThrows(SecurityException.class, () -> guarded.register(grant, "remote", hybrid,
        Map.of(new Identity("D001"), Map.of("properties.p_in", new Identity("cp1")))));
    verifyNoInteractions(kafka, catalog);
  }

  @Test
  void scheduleUsesDedicatedCredentialAndOnlyPreviews() {
    service.poll();
    verify(acquisition, times(5)).access("Bearer " + "s".repeat(32), "plant-a", true);
    verify(sync).preview(eq(grant), eq(hybrid), eq(Method.HTTP), argThat(batch -> batch.entries().size() == 6));
    verifyNoMoreInteractions(sync);
    String path = "GET /v1/spaces/plant-a/sources/" + hybrid.ref().sourceInstanceId().value() + "/catalog?pageNumber=";
    assertEquals(List.of(path + 1, path + "2&snapshotVersion=7", path + "3&snapshotVersion=7"), requests);
  }

  @Test
  void revocationBetweenPagesAndAtConfirmationDoesNotExposeRows() throws Exception {
    var action = service.new Request(user, "plant-a", "remote", true);
    when(acquisition.access(user, "plant-a", true)).thenReturn(grant).thenThrow(new SecurityException());
    assertThrows(SecurityException.class, action::pull);
    assertEquals(1, calls.get());

    var request = new MockHttpServletRequest();
    request.addHeader("Authorization", user);
    var controller = new CatalogSyncController(service);
    var denied = assertThrows(SecurityException.class, () -> controller.confirm("plant-a", "remote", request));
    assertEquals(403, controller.failure(denied).getStatusCode().value());
    assertEquals(Map.of("code", "FORBIDDEN"), controller.failure(denied).getBody());
    verifyNoInteractions(sync);
  }

  @Test
  void externalSourceForbidsLocalEditsAndRejectsRevokedPeer() {
    var action = service.new Request(user, "plant-a", "remote", true);
    assertThrows(SecurityException.class, () -> action.file(Method.CSV, InputStream.nullInputStream()));
    assertThrows(SecurityException.class, () -> action.discover(new Revision("7"), 0, 0, 1));
    credentials.setProperty("peer." + hybrid.ref().sourceInstanceId().value(), "x".repeat(32));
    assertThrows(SecurityException.class, () -> action.confirm(new Revision("7"), Map.of()));
    assertEquals(1, calls.get());
    verifyNoInteractions(sync);
  }

  @Test
  void discoveryUsesParsedSamplesAndRejectsAnyFailedRecord() throws Exception {
    var raw = Files.readString(samples.resolve("local/message.json"));
    var good = new AcquisitionService.Preview(0, "0", raw, codec.parse(local, 0, 0, raw), null);
    var bad = new AcquisitionService.Preview(0, "1", "{}", List.of(), "/deviceId");
    when(acquisition.preview(grant, "local", local, 0, 0, 2))
        .thenReturn(List.of(good, bad)).thenReturn(List.of(good, good));
    var action = service.new Request(user, "plant-a", "local", true);
    assertThrows(RunStartException.class, () -> action.discover(new Revision("3"), 0, 0, 2));
    verifyNoInteractions(sync);
    action.discover(new Revision("3"), 0, 0, 2);
    verify(sync).preview(eq(grant), eq(local), eq(Method.DISCOVERY), argThat(batch -> batch.entries().size() == 2));
  }

  @Test
  void localImportValidatesScopeVersionUtf8AndCellType() throws Exception {
    var source = Source.of(local.ref());
    var csv = Files.readString(samples.resolve("local/catalog.csv"));
    var excel = Files.readAllBytes(samples.resolve("local/catalog.xlsx"));
    var entries = CatalogFile.read(source, Method.XLSX, new ByteArrayInputStream(excel)).entries();
    assertEquals(entries, CatalogFile.read(source, Method.CSV, bytes("\uFEFF" + csv)).entries());
    assertThrows(SecurityException.class, () -> CatalogFile.read(Source.of(hybrid.ref()), Method.CSV, bytes(csv)));
    assertThrows(RunStartException.class, () -> CatalogFile.read(source, Method.CSV,
        bytes(csv.replaceFirst(",3,", ",2,"))));
    assertThrows(RunStartException.class, () -> CatalogFile.read(source, Method.CSV,
        new ByteArrayInputStream(new byte[]{(byte) 0xff})));
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(excel))) {
      book.getSheetAt(0).getRow(1).getCell(4).setCellFormula("1+1");
      var output = new ByteArrayOutputStream();
      book.write(output);
      assertThrows(RunStartException.class, () -> CatalogFile.read(source, Method.XLSX,
          new ByteArrayInputStream(output.toByteArray())));
    }
  }

  private static InputStream bytes(String value) {
    return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
  }
}
