package io.gewu.platform.json;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import org.junit.jupiter.api.Test;

class ManifestJsonCodecTest {
  static final String VALID =
      """
{"packageFormatVersion":"1.1-candidate","packageId":"gewu-unit-convert","packageVersion":"0.1.0","operatorType":"gewu.transform.unit-convert","definition":"definition.json","configSchema":"schemas/config.schema.json","compatibility":{"backendSdkMajor":1,"frontendBridgeMajor":1,"javaRelease":17,"contractProfile":"wp01-candidate-1"},"requiredCapabilities":[],"providedCapabilities":[],"frontend":{"mode":"iframe","entry":"frontend/index.html","previewContextProfile":"PACKAGE_PREVIEW_V1","requestedCapabilities":["config.validate"]},"backend":{"mode":"java-plugin","entryJar":"backend/operator.jar","dependencyDirectory":"backend/lib","plannerClass":"example.ConvertPlanner","factoryClass":"example.ConvertFactory"}}
""";

  @Test
  void roundtripDescriptorDoesNotClaimInstallationOrGrantedCapabilities() {
    var codec = new ManifestJsonCodec();
    Manifest m = codec.read(VALID);
    assertEquals(17, m.compatibility().javaRelease());
    assertEquals(m, codec.read(codec.write(m)));
    assertTrue(m.frontend().requestedCapabilities().contains("config.validate"));
  }

  @Test
  void unknownSemanticFieldsMissingRequiredAndInvalidPathsAreRejected() {
    var c = new ManifestJsonCodec();
    for (String s :
        new String[] {
          VALID.replace("\"requiredCapabilities\":[],", ""),
          VALID.replace("\"javaRelease\":17", "\"javaRelease\":25"),
          VALID.replace("definition.json", "../definition.json"),
          VALID.replace("\"entry\":", "\"allowEverything\":true,\"entry\":"),
          VALID.replace("\"providedCapabilities\":[]", "\"providedCapabilities\":null")
        }) assertThrows(WireException.class, () -> c.read(s));
  }

  @Test
  void packageBindsReadOnlyOperationAndCodecAndPreservesLegacyEncoding() {
    String operation = """
        {"id":"dimension","interfaceProfile":"PACKAGE_ASYNC_EXECUTOR_V1",
         "implementationClass":"example.Dimension","operationRevision":"1",
         "parameterSchema":"schemas/query.json","resultSchema":"schemas/result.json",
         "continuationSchema":"schemas/context.json","effectMode":"READ_ONLY","requestedCapabilities":[]}
        """.strip();
    String codec = """
        {"id":"cached","interfaceProfile":"PUBLIC_VALUE_CODEC_V1","implementationClass":"example.Cached",
         "formatVersion":"1","valueSchema":"schemas/value.json"}
        """.strip();
    String json = VALID.replace("\"requiredCapabilities\":[]",
        "\"requiredCapabilities\":[\"STRICT_ASYNC_V1\",\"PACKAGE_ASYNC_EXECUTOR_V1\",\"CUSTOM_CODEC_V1\"]")
        .replace("\"plannerClass\":", "\"asyncOperations\":[" + operation + "],\"codecs\":[" + codec + "],\"plannerClass\":");
    var reader = new ManifestJsonCodec();
    var manifest = assertDoesNotThrow(() -> reader.read(json));
    assertEquals(manifest, reader.read(reader.write(manifest)));
    assertFalse(reader.write(reader.read(VALID)).contains("asyncOperations"));
    assertFalse(reader.write(reader.read(VALID)).contains("codecs"));
    for (String invalid : new String[] {json.replace(operation,operation + "," + operation),
        json.replace("READ_ONLY","WRITE"), json.replace("PUBLIC_VALUE_CODEC_V1","OTHER"),
        json.replace("\"CUSTOM_CODEC_V1\"", "\"UNKNOWN_CODEC\"")}) {
      assertThrows(WireException.class, () -> reader.read(invalid));
    }
  }

  @Test
  void diagnosticsLocateSpecificManifestField() {
    var e =
        assertThrows(
            WireException.class,
            () ->
                new ManifestJsonCodec()
                    .read(VALID.replace("\"javaRelease\":17", "\"javaRelease\":\"17\"")));
    assertEquals("/compatibility/javaRelease", e.diagnostic().location().jsonPointer());
  }

  @Test
  void optionalFallbackAndAnnotationsAreExplicit() {
    var c = new ManifestJsonCodec();
    var m =
        c.read(
            VALID.replace(
                "\"requiredCapabilities\":[]",
                "\"optionalCapabilities\":{\"preview.help\":\"OMIT_FEATURE\"},\"annotations\":{\"vendor:note\":\"non-semantic\"},\"requiredCapabilities\":[]"));
    assertEquals(
        CapabilityNegotiator.Fallback.OMIT_FEATURE, m.optionalCapabilities().get("preview.help"));
    assertThrows(
        WireException.class,
        () ->
            c.read(
                VALID.replace(
                    "\"requiredCapabilities\":[]",
                    "\"optionalCapabilities\":{\"x\":\"IGNORE_BUSINESS_ERROR\"},\"requiredCapabilities\":[]")));
  }
}
