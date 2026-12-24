package io.gewu.platform.workbench.graph.client;

import io.gewu.platform.contracts.DataStreamContract;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.plan.SamplingTrial.*;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.servicehttp.FeignJsonTransport;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** 工作台委托用户读取样本。Worker 仅收到独立服务凭据和裁剪后的固定输入。 */
public final class HttpSamplingTrials implements SamplingTrials.Gateway {
  private final Supplier<URI> control;
  private final Supplier<URI> worker;
  private final String token;
  private final Duration timeout;
  private final FeignJsonTransport transport;

  public HttpSamplingTrials(Supplier<URI> control, Supplier<URI> worker, String token, Duration timeout) {
    if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("TRIAL_TOKEN_REQUIRED");
    this.control = control;
    this.worker = worker;
    this.token = token;
    this.timeout = timeout;
    transport = new FeignJsonTransport(timeout);
  }

  public Evidence execute(Command command) {
    var response = post(worker, "/internal/worker/sampling-trial", "X-Gewu-Service-Authorization",
        "Bearer " + token, WorkerPreparationCodec.write(command));
    try {
      var body = WorkerPreparationCodec.read(response, JsonNode.class);
      GraphDocuments.exact(body, "runScope", "planFingerprint", "fixtureDigest", "selectedNodeId",
          "nodes", "processed", "total", "truncated", "observations");
      if (!body.path("truncated").isBoolean() || !body.path("processed").isIntegralNumber()
          || !body.path("total").isIntegralNumber()) throw new IllegalArgumentException();
      return WorkerPreparationCodec.read(response, Evidence.class);
    } catch (RuntimeException malformed) {
      throw new GraphException("TRIAL_EVIDENCE_MISMATCH", 502);
    }
  }

  public JsonNode sample(String bearer, DataStreamContract stream, SamplingTrials.Preview preview) {
    var declaration = GraphDocuments.read(new DataStreamJsonCodec().writeStream(stream));
    var body = GraphDocuments.write(Map.of("stream", declaration, "topic", preview.topic(),
        "partition", preview.partition(), "position", preview.position(), "limit", preview.limit()));
    var path = "/api/control/spaces/" + stream.ref().spaceId().value() + "/acquisition/preview";
    return WorkerPreparationCodec.read(post(control, path, "Authorization", bearer, body), JsonNode.class);
  }

  private byte[] post(Supplier<URI> endpoint, String path, String header, String bearer, String body) {
    if (body.getBytes(StandardCharsets.UTF_8).length > WorkerPreparationCodec.MAX_BYTES)
      throw new GraphException("TRIAL_INPUT_LIMIT", 413);
    try {
      var response = transport.send("POST", endpoint.get().resolve(path),
          Map.of(header, bearer, "Content-Type", "application/json", "Accept", "application/json"),
          body, timeout, WorkerPreparationCodec.MAX_BYTES);
      if (response.statusCode() == 200) return response.body();
      if (endpoint == control && Set.of(401, 403).contains(response.statusCode()))
        throw new GraphException("TRIAL_SAMPLE_DENIED", 403);
      if (response.statusCode() == 422) throw new GraphException("TRIAL_EXECUTION_REJECTED", 422);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (IOException failure) {
      throw new GraphException("TRIAL_RESULT_UNKNOWN", 503);
    }
    throw new GraphException("TRIAL_UNAVAILABLE", 503);
  }
}
