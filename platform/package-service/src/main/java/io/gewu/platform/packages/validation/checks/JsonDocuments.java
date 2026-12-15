package io.gewu.platform.packages.validation.checks;

import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.ArchiveIndex;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import tools.jackson.core.*;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

/** JSON documents use the same strict parsing policy as T01, without exposing Jackson in SDK. */
public final class JsonDocuments {
  public static final JsonMapper MAPPER =
      JsonMapper.builder(
              JsonFactory.builder()
                  .streamReadConstraints(
                      StreamReadConstraints.builder()
                          .maxNestingDepth(64)
                          .maxStringLength(1048576)
                          .maxNumberLength(256)
                          .build())
                  .build())
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private JsonDocuments() {}

  public static String text(ArchiveIndex.Entry e, ValidationProfile p) throws IOException {
    if (e.bytes() > p.jsonBytes())
      throw ValidationFailure.of("JSON_LIMIT", e.name(), "JSON document byte budget exceeded");
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(Files.readAllBytes(e.content())))
          .toString();
    } catch (CharacterCodingException x) {
      throw ValidationFailure.of("JSON_ENCODING", e.name(), "JSON must be strict UTF-8");
    }
  }

  public static JsonNode read(ArchiveIndex.Entry e, ValidationProfile p) throws IOException {
    String text = text(e, p);
    try {
      var n = MAPPER.readTree(text);
      if (n == null || n.isMissingNode()) throw new IllegalArgumentException();
      return n;
    } catch (RuntimeException x) {
      throw ValidationFailure.of(
          "JSON_INVALID", e.name(), "Malformed, duplicate, trailing or over-limit JSON");
    }
  }

  public static String pointer(String parent, String name) {
    return parent + "/" + name.replace("~", "~0").replace("/", "~1");
  }
}
