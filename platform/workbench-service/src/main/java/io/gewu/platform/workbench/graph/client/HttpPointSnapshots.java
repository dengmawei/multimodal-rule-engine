package io.gewu.platform.workbench.graph.client;

import io.gewu.platform.contracts.BindingSnapshot;
import io.gewu.platform.contracts.Identity;
import tools.jackson.databind.JsonNode;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import io.gewu.platform.json.AssetBindingSnapshotJsonCodec;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import io.gewu.platform.workbench.graph.application.GraphDocuments;
import io.gewu.platform.workbench.graph.application.GraphPointBindings;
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
    var response = get(bearer, "/api/control/spaces/" + space.value() + "/assets", timeout);
    if (Set.of(401, 403).contains(response.statusCode())) return null;
    if (response.statusCode() != 200) throw new IOException("ASSET_SERVICE_UNAVAILABLE");
    try {
      return GraphDocuments.read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body())).toString());
    } catch (RuntimeException malformed) {
      throw new IOException("ASSET_DIRECTORY_INVALID");
    }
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
