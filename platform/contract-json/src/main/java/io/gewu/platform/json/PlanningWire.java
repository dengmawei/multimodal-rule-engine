package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 设计期父子进程之间的固定协议。HTTP 层需要另外建立权限和可信包绑定。 */
public final class PlanningWire {
  public static final int MAX_BYTES = 262_144;
  private static final String PROFILE = "node-planning-v1";
  // 配置的每层原生对象在 IPC 中会增加类型标签层。独立限制保持已有 WP01 JSON profile。
  private static final tools.jackson.databind.json.JsonMapper MAPPER = JsonSupport.mapper(256);
  public enum Phase { DISCOVER, RESOLVE }

  public record Request(String profile, Phase phase, Identity attemptId, PackageDigest packageDigest,
      String operatorType, String configJson, PackageDigest configFingerprint, ResolveContext context,
      PortShape fixedPorts, boolean dynamicPorts, PortShape discoveredPorts, InputContracts inputs) {
    public Request {
      if (!PROFILE.equals(profile)) throw new IllegalArgumentException("planning profile required");
      Objects.requireNonNull(phase);
      Objects.requireNonNull(attemptId);
      Objects.requireNonNull(packageDigest);
      if (operatorType == null || operatorType.length() > 1024
          || !operatorType.matches("[a-z][a-z0-9_-]*([.][a-z][a-z0-9_-]*)+"))
        throw new IllegalArgumentException("bounded operator type required");
      Objects.requireNonNull(configJson);
      Objects.requireNonNull(configFingerprint);
      Objects.requireNonNull(context);
      context = context.withBinding(new ResolveContext.Binding(packageDigest,operatorType,configFingerprint));
      if (dynamicPorts == (fixedPorts != null)) throw new IllegalArgumentException("one port discovery source required");
      if (phase == Phase.DISCOVER ? discoveredPorts != null || inputs != null : discoveredPorts == null || inputs == null)
        throw new IllegalArgumentException("input contracts only allowed during resolve");
    }

    public static Request discover(Identity attempt, PackageDigest digest, String operatorType,
        ConfigurationJsonCodec.Document config, ResolveContext context, PortShape fixedPorts) {
      return new Request(PROFILE,Phase.DISCOVER,attempt,digest,operatorType,config.json(),config.fingerprint(),
          context,fixedPorts,fixedPorts == null,null,null);
    }

    public Request resolve(Identity attempt, PortShape discovery, InputContracts inputs) {
      if (phase != Phase.DISCOVER) throw new IllegalStateException("discovery request required");
      return new Request(PROFILE,Phase.RESOLVE,attempt,packageDigest,operatorType,configJson,configFingerprint,
          context,fixedPorts,dynamicPorts,discovery,inputs);
    }
  }

  public record Response(PackageDigest requestDigest, Phase phase, String code, PortShape ports,
      ResolvedNode resolved, List<Diagnostic> diagnostics) {
    public Response {
      Objects.requireNonNull(requestDigest);
      Objects.requireNonNull(phase);
      new Identity(code);
      diagnostics = List.copyOf(diagnostics);
      if (diagnostics.size() > 64) throw new IllegalArgumentException("too many planning diagnostics");
      boolean complete = code.equals("OK");
      if (complete) {
        if (phase == Phase.DISCOVER ? ports == null || resolved != null : ports != null || resolved == null)
          throw new IllegalArgumentException("planning phase output mismatch");
      } else if (ports != null || resolved != null) {
        throw new IllegalArgumentException("rejected planning has no output");
      }
    }
  }

  public static String write(Request request) { return encode(request); }
  public static String write(Response response) { return encode(response); }
  public static Request request(String json) {
    return decode(json, Request.class);
  }
  public static Response response(String json) {
    return decode(json, Response.class);
  }
  public static PackageDigest digest(String json) { return PackageDigest.ofBytes(bounded(json).getBytes(StandardCharsets.UTF_8)); }

  static <T> T decode(String json, Class<T> type) {
    return type.cast(RecordWire.read(JsonSupport.parse(MAPPER,bounded(json)),type,""));
  }

  static String encode(Object value) {
    String json = bounded(JsonSupport.write(RecordWire.write(value)));
    // 使用接收方同样的深度预算，发送端不得签出接收方无法解析的 JSON。
    JsonSupport.parse(MAPPER,json);
    return json;
  }

  private static String bounded(String json) {
    if (json == null || json.length() > MAX_BYTES || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES
        || !StandardCharsets.UTF_8.newEncoder().canEncode(json))
      throw new WireException("","planning wire exceeds profile");
    return json;
  }
}
