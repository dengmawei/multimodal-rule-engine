package io.gewu.platform.json;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.util.*;

/** 工作台与包服务之间的规划协议。与包服务和隔离 JVM 的协议分开签收。 */
public final class PackagePlanningWire {
  public static final int MAX_BYTES = PlanningWire.MAX_BYTES;
  private PackagePlanningWire() {}

  public record Context(Revision revision, Map<Identity, ResourceSnapshot> resources) {
    public Context {
      Objects.requireNonNull(revision);
      resources = Map.copyOf(resources);
      resources.forEach((id, value) -> {
        if (!id.equals(value.resourceId())) throw new IllegalArgumentException("resource identity mismatch");
      });
    }
  }

  public record Node(Identity spaceId, Identity nodeId, PackageDigest packageDigest, String operatorType,
      Revision catalogGeneration, String configJson, Context context) {
    public Node {
      Objects.requireNonNull(spaceId);
      Objects.requireNonNull(nodeId);
      Objects.requireNonNull(packageDigest);
      if (operatorType == null || operatorType.length() > 1024
          || !operatorType.matches("[a-z][a-z0-9_-]*([.][a-z][a-z0-9_-]*)+"))
        throw new IllegalArgumentException("bounded operator type required");
      Long.parseLong(catalogGeneration.value());
      if (configJson == null || configJson.length() > ConfigurationJsonCodec.MAX_BYTES)
        throw new IllegalArgumentException("bounded configuration required");
      Objects.requireNonNull(context);
    }
  }

  public record Request(Identity requestId, PlanningWire.Phase phase, Node node,
      PackageDigest discoveryDigest, InputContracts inputs) {
    public Request {
      Objects.requireNonNull(requestId);
      Objects.requireNonNull(phase);
      Objects.requireNonNull(node);
      if (phase == PlanningWire.Phase.DISCOVER ? inputs != null || discoveryDigest != null
          : inputs == null || discoveryDigest == null)
        throw new IllegalArgumentException("resolution requires exact discovery and inputs");
    }
  }

  public record Basis(Identity catalogOperation, Identity validationAttempt, PackageDigest inventoryDigest) {
    public Basis {
      Objects.requireNonNull(catalogOperation);
      Objects.requireNonNull(validationAttempt);
      Objects.requireNonNull(inventoryDigest);
    }
  }

  public record Definition(String canonicalConfigJson, PackageDigest configFingerprint, PortShape ports) {
    public Definition {
      Objects.requireNonNull(canonicalConfigJson);
      Objects.requireNonNull(configFingerprint);
      Objects.requireNonNull(ports);
    }
  }

  public record Response(PackageDigest requestDigest, PlanningWire.Phase phase, String code, Basis basis,
      PackageDigest discoveryDigest, Definition definition, ResolvedNode resolved, List<Diagnostic> diagnostics) {
    public Response {
      Objects.requireNonNull(requestDigest);
      Objects.requireNonNull(phase);
      new Identity(code);
      diagnostics = List.copyOf(diagnostics);
      if (diagnostics.size() > 64) throw new IllegalArgumentException("too many planning diagnostics");
      if (code.equals("OK")) {
        Objects.requireNonNull(basis);
        Objects.requireNonNull(discoveryDigest);
        if (phase == PlanningWire.Phase.DISCOVER ? definition == null || resolved != null
            : definition != null || resolved == null)
          throw new IllegalArgumentException("response phase mismatch");
      } else if (basis != null || discoveryDigest != null || definition != null || resolved != null) {
        throw new IllegalArgumentException("rejection cannot carry proof");
      }
    }
  }

  public static String write(Request value) { return PlanningWire.encode(value); }
  public static String write(Response value) { return PlanningWire.encode(value); }
  public static Request request(String json) { return PlanningWire.decode(json, Request.class); }
  public static Response response(String json) { return PlanningWire.decode(json, Response.class); }

  public static PackageDigest discoveryDigest(Node node, Basis basis, Definition definition) {
    // 集合语义必须跨不同 JVM 保持稳定，资源及端口实际值不能被代次或 ID 单独替代。
    var key = new StringBuilder("package-planning-v1");
    for (var part : List.of(node, basis, definition))
      key.append('|').append(PlanningWire.digest(JsonSupport.write(RecordWire.writeStable(part))).value());
    return PlanningWire.digest(key.toString());
  }
}
