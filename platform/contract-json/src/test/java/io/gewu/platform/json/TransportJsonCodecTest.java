package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class TransportJsonCodecTest {
  @Test
  void scopedRequestsAndPreviewRevisionsRoundtrip() {
    var c = new TransportJsonCodec();
    var request =
        new InstallContracts.UploadRequest(
            new RequestIdentity(new Identity("s"), new Identity("u"), "UPLOAD", new Identity("r")),
            null,
            123L);
    assertEquals(request, c.read(c.write(request), InstallContracts.UploadRequest.class));
    var preview =
        new PreviewContext(
            new Identity("session"),
            new Identity("page"),
            new Identity("temp"),
            new PackageDigest("sha256:" + "a".repeat(64)),
            new Identity("s"),
            "PACKAGE_PREVIEW",
            new Revision("9007199254740993"),
            new Revision("0"),
            null,
            true,
            Set.of());
    String json = c.write(preview);
    assertTrue(json.contains("\"editRevision\":\"9007199254740993\""));
    assertTrue(json.contains("\"persistedGraphRevision\":null"));
    assertEquals(preview, c.read(json, PreviewContext.class));
  }

  @Test
  void errorsAreStructuredAndUnknownFieldsRejected() {
    var c = new TransportJsonCodec();
    assertThrows(
        WireException.class,
        () ->
            c.read(
                "{\"spaceId\":\"s\",\"operationId\":\"o\",\"approve\":true}",
                InstallContracts.OperationQuery.class));
    var q =
        c.read("{\"spaceId\":\"s\",\"operationId\":\"o\"}", InstallContracts.OperationQuery.class);
    assertEquals("o", q.operationId().value());
    assertThrows(
        WireException.class,
        () ->
            c.read(
                "{\"spaceId\":12,\"operationId\":\"o\"}", InstallContracts.OperationQuery.class));
  }

  @Test
  void omittedOptionalIsAllowedButExplicitNullIsNot() {
    var c = new TransportJsonCodec();
    String request =
        "{\"identity\":{\"spaceId\":\"s\",\"actorId\":\"u\",\"action\":\"UPLOAD\",\"requestId\":\"r\"}}";
    assertNull(c.read(request, InstallContracts.UploadRequest.class).expectedDigest());
    assertThrows(
        WireException.class,
        () ->
            c.read(
                request.substring(0, request.length() - 1) + ",\"expectedDigest\":null}",
                InstallContracts.UploadRequest.class));
    String diagnostic =
        "{\"code\":\"X\",\"severity\":\"ERROR\",\"phase\":\"CONTRACT\",\"location\":{},\"message\":\"bad\",\"retryable\":false}";
    assertNotNull(c.read(diagnostic, Diagnostic.class));
    assertThrows(
        WireException.class,
        () ->
            c.read(
                diagnostic.replace("\"location\":{}", "\"location\":{\"entryClass\":null}"),
                Diagnostic.class));
  }

  @Test
  void previewMustExplicitlyDeclareNoPersistedGraph() {
    var c = new TransportJsonCodec();
    String json =
        "{\"sessionId\":\"s\",\"pageInstanceId\":\"p\",\"nodeId\":\"n\",\"packageDigest\":\"sha256:"
            + "a".repeat(64)
            + "\",\"spaceId\":\"space\",\"contextKind\":\"PACKAGE_PREVIEW\",\"editRevision\":\"0\",\"contextRevision\":\"0\",\"readOnly\":false,\"capabilities\":[]}";
    assertThrows(WireException.class, () -> c.read(json, PreviewContext.class));
    assertNotNull(
        c.read(
            json.substring(0, json.length() - 1) + ",\"persistedGraphRevision\":null}",
            PreviewContext.class));
  }
}
