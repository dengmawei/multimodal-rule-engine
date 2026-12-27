package io.gewu.platform.control.api;

import static io.gewu.platform.control.api.CatalogController.*;
import static io.gewu.platform.control.client.ControlJson.text;

import io.gewu.platform.asset.MeteringResources.Location;
import io.gewu.platform.asset.MeteringResources.LocationKind;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.json.WireException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** 工作台只提交精确引用或资源正文。响应只含获准投影，失败不暴露位置、原文或上游查证线索。 */
final class MeteringHttp {
  private MeteringHttp() {}

  static Location target(String kind, String id) {
    return new Location(LocationKind.valueOf(kind), new Identity(id));
  }

  static AssetResourceRef ref(String space, String kind, String id, String version) {
    return new AssetResourceRef(new Identity(space), AssetResourceRef.Kind.valueOf(kind),
        new Identity(id), new Revision(version));
  }

  static AssetResourceRef ref(JsonNode node) {
    shape(node, "spaceId", "kind", "resourceId", "version");
    return ref(text(node, "spaceId"), text(node, "kind"), text(node, "resourceId"), text(node, "version"));
  }

  static Optional<AssetResourceRef> calendar(JsonNode input) {
    if (input == null || !input.isObject() || input.size() != 2 || !input.has("calendar")) throw invalid();
    new Revision(text(input, "expectedRevision"));
    var calendar = input.get("calendar");
    if (calendar.isNull()) return Optional.empty();

    shape(calendar, "spaceId", "resourceId", "publishedVersion", "origin");
    if (!"ASSET_INHERITED".equals(text(calendar, "origin"))) throw invalid();
    return Optional.of(ref(text(calendar, "spaceId"), "PRODUCTION_CALENDAR",
        text(calendar, "resourceId"), text(calendar, "publishedVersion")));
  }

  interface Action {
    Object execute() throws IOException;
  }

  static ResponseEntity<?> respond(Action action) {
    try {
      byte[] json = ControlJson.write(action.execute()).getBytes(StandardCharsets.UTF_8);
      if (json.length > 1_048_576) return error(413, "RESPONSE_LIMIT");
      return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
          .header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff").body(json);
    } catch (SecurityException denied) {
      return error(403, "ACCESS_DENIED");
    } catch (RunStartException failure) {
      return switch (failure.status()) {
        case 401, 403 -> error(failure.status(), "ACCESS_DENIED");
        case 413 -> error(413, "REQUEST_LIMIT");
        case 400 -> error(400, "INVALID_REQUEST");
        default -> error(503, "RESULT_UNKNOWN");
      };
    } catch (WireException failure) {
      return contract(failure.diagnostic().code());
    } catch (PointContractException failure) {
      return contract(failure.code());
    } catch (IllegalArgumentException | JacksonException failure) {
      if ("ASSET_REVISION_CONFLICT".equals(failure.getMessage())) return error(409, "ASSET_REVISION_CONFLICT");
      return error(400, "INVALID_REQUEST");
    } catch (IOException | RuntimeException unknown) {
      // 写入可能已提交。只能按原位置和精确版本重新 GET，不在控制端重试写入。
      return error(503, "RESULT_UNKNOWN");
    }
  }

  private static ResponseEntity<?> contract(String code) {
    return switch (code) {
      case "SPACE_MISMATCH", "SCOPE_DENIED" -> error(403, "ACCESS_DENIED");
      case "CALENDAR_VERSION_MISSING", "METERING_VERSION_MISSING", "RELATION_ENDPOINT_MISSING" -> error(404, code);
      case "CALENDAR_SOURCE_AMBIGUOUS", "RESOURCE_VERSION_CONFLICT" -> error(409, code);
      default -> error(400, code);
    };
  }

  private static ResponseEntity<?> error(int status, String code) {
    return reply(status, Map.of("code", code));
  }
}
