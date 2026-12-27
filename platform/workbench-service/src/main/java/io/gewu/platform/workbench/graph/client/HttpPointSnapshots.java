package io.gewu.platform.workbench.graph.client;

import io.gewu.platform.contracts.BindingSnapshot;
import io.gewu.platform.contracts.AssetResourceRef;
import io.gewu.platform.contracts.Identity;
import tools.jackson.databind.JsonNode;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.application.GraphPointBindings;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/** 控制服务以当前用户身份核权。无权与引用不存在统一拒绝，不把服务故障误报为缺绑。 */
public final class HttpPointSnapshots implements GraphPointBindings.Reader {
  private final Supplier<URI> origin;
  private final Duration timeout;
  private final FeignJsonTransport http;

  public HttpPointSnapshots(Supplier<URI> origin, Duration timeout) {
    this.origin = origin;
    this.timeout = timeout;
    this.http = new FeignJsonTransport(timeout);
  }

  @Override
  public JsonNode directory(String bearer, Identity space) throws IOException, InterruptedException {
    return document(bearer, "/api/control/spaces/" + space.value() + "/assets");
  }

  /** 组位置决定默认日历。精确版本仍用同一身份逐一读取，目录条目不能替代正文授权。 */
  @Override
  public JsonNode metering(String bearer, Identity space, Identity group, AssetResourceRef ref)
      throws IOException, InterruptedException {
    var path = "/api/control/spaces/" + space.value() + "/assets/metering/GROUP/" + group.value();
    if (ref != null) {
      if (!space.equals(ref.spaceId())) throw new IllegalArgumentException();
      path += "/" + ref.kind() + "/" + ref.resourceId().value() + "/" + ref.version().value();
    }
    return document(bearer, path);
  }

  private JsonNode document(String bearer, String path) throws IOException, InterruptedException {
    var response = get(bearer, path, timeout);
    if (Set.of(401, 403).contains(response.statusCode())) return null;
    if (!Set.of(200, 404, 409).contains(response.statusCode())) throw new IOException("ASSET_SERVICE_UNAVAILABLE");
    JsonNode body;
    try {
      body = GraphDocuments.read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body())).toString());
    } catch (RuntimeException malformed) {
      throw new IOException("ASSET_DIRECTORY_INVALID");
    }
    if (response.statusCode() == 200) return body;
    var code = body.path("code").asString("");
    if (Set.of("CALENDAR_VERSION_MISSING", "METERING_VERSION_MISSING", "CALENDAR_SOURCE_AMBIGUOUS").contains(code))
      throw new GraphException(code, response.statusCode());
    throw new IOException("ASSET_SERVICE_UNAVAILABLE");
  }

  public BindingSnapshot read(String bearer, SnapshotRef ref, Duration remaining)
      throws IOException, InterruptedException {
    String path = "/api/control/spaces/" + ref.spaceId().value() + "/assets/groups/" + ref.groupId().value()
        + "/snapshot?revision=" + ref.revision().value() + "&contentDigest=" + ref.contentDigest().value();
    var response = get(bearer, path, remaining);
    if (Set.of(400, 401, 403, 404, 409).contains(response.statusCode())) return null;
    if (response.statusCode() != 200) throw new IOException("ASSET_SERVICE_UNAVAILABLE");

    var json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body())).toString();
    return new AssetBindingSnapshotJsonCodec().readAny(json, ref, new ReadScope(ref.spaceId(), Set.of(ref.groupId())));
  }

  private FeignJsonTransport.Reply get(String bearer, String path, Duration remaining)
      throws IOException, InterruptedException {
    try {
      return http.send("GET", origin.get().resolve(path), Map.of("Authorization", bearer, "Accept", "application/json"),
          null, remaining.compareTo(timeout) < 0 ? remaining : timeout, GraphDocuments.MAX_BYTES);
    } catch (RuntimeException failure) {
      throw new IOException("ASSET_SERVICE_UNAVAILABLE");
    }
  }
}
