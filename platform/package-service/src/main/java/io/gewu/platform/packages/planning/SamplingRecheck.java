package io.gewu.platform.packages.planning;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.*;
import io.gewu.platform.json.PackagePlanningWire.*;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.*;
import java.util.function.LongSupplier;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * 保存已审核的确定性规划内容，不保存用户凭据、授权决定、原材料或请求号。
 * 每次仍由包服务重新打开目录读取和私有会话；其他服务实例和冷启动均走完整隔离过程。
 */
final class SamplingRecheck {
  // 随服务制品审查的完整包版本。清单不能授信，非清单材料、更新包或未知实现均须隔离执行。
  private static final Map<String,String> REVIEWED = Map.of(
      "asset.input", "sha256:7f8b1722768a934320deec8818c4d89c3a7be100023feec19a3c7121e1924a57",
      "asset.associate", "sha256:b7270554443ab7298d40ff5412d3b691c41bf15cab3b6f9901e49094ef7a8198",
      "field.arithmetic", "sha256:530dd52783fbdc46f8da0f1d8bee3775612ee62438a9cb67429d05897b825b9e",
      "relation.group", "sha256:c624956941ff33e3e75ccea1af0ab8a925acad10da9f75c094c967c232811764",
      "collection.statistics", "sha256:2ad6a16954d77e1fd264ea1cd642dbe596714830c29d1752caf54374be04e91b",
      "gewu.result.publish", "sha256:ad573b5d141fba337bdb6ba6fc2a281dd99fe977240ee5ddcc122bf9ff0683d5");

  private static final long LIFE = SECONDS.toNanos(90);
  private static final int LIMIT = 128;
  private static final int MAX_BYTES = 8 * 1024 * 1024;

  record Key(Scope scope, String user, String service, PackageDigest approval, PackageDigest node,
             Basis basis, PackageDigest original, PackageDigest material) {}
  record Pair(Definition definition, PackageDigest discovery, PackageDigest inputs, ResolvedNode result) {}
  private record Entry(Pair pair, long inserted, int size) {}
  private final LinkedHashMap<Key,Entry> entries = new LinkedHashMap<>();
  private final LongSupplier nanos;
  private int bytes;

  SamplingRecheck(LongSupplier nanos) { this.nanos = nanos; }

  static boolean eligible(PackageDigest approval, Node node) {
    return approval != null && node.packageDigest().value().equals(REVIEWED.get(node.operatorType()));
  }

  static Key key(Scope scope, String user, String service, PackageDigest approval, Node node, Basis basis,
                 PackageDigest original, PackageDigest material) {
    if (!eligible(approval, node) || !scope.spaceId().equals(node.spaceId().value())) return null;
    return new Key(scope, user, service, approval, PlanningFingerprint.of("sampling-node-v1", node),
        basis, original, material);
  }

  // 沿用规划服务的回收时钟。即使后续没有同键请求，也不继续保留过期内容。
  synchronized void discardExpired() {
    long now = nanos.getAsLong();
    var rows = entries.values().iterator();
    while (rows.hasNext()) {
      var entry = rows.next();
      if (now - entry.inserted() < LIFE) break;
      bytes -= entry.size();
      rows.remove();
    }
  }

  // 发现不接收输入。解析须核对本次发现摘要与各端口有序上游，变化时完整重做，不回退旧结果。
  synchronized Pair find(Key key, Request request) {
    if (key == null) return null;
    var current = entries.get(key);
    if (current == null) return null;
    if (nanos.getAsLong() - current.inserted() >= LIFE) {
      bytes -= entries.remove(key).size();
      return null;
    }
    var pair = current.pair();
    if (!pair.discovery().equals(PackagePlanningWire.discoveryDigest(request.node(), key.basis(), pair.definition())))
      return null;
    if (request.phase() == PlanningWire.Phase.RESOLVE && (!pair.discovery().equals(request.discoveryDigest())
        || !pair.inputs().equals(PlanningFingerprint.of("sampling-inputs-v1", request.inputs())))) return null;
    return pair;
  }

  // 只有完整成功、已关闭的解析可登记。发现单独成功、含诊断、结果未知及大对象均不登记。
  synchronized void remember(Key key, Request request, Definition definition, Response resolved) {
    if (key == null || request.phase() != PlanningWire.Phase.RESOLVE || request.phase() != resolved.phase()
        || !"OK".equals(resolved.code())
        || !resolved.diagnostics().isEmpty() || !key.basis().equals(resolved.basis())
        || !request.discoveryDigest().equals(resolved.discoveryDigest())
        || !request.discoveryDigest().equals(PackagePlanningWire.discoveryDigest(request.node(), key.basis(), definition)))
      return;
    int size = PackagePlanningWire.write(resolved).getBytes(java.nio.charset.StandardCharsets.UTF_8).length
        + definition.canonicalConfigJson().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    if (size > MAX_BYTES / 8) return;
    var pair = new Pair(definition, resolved.discoveryDigest(),
        PlanningFingerprint.of("sampling-inputs-v1", request.inputs()), resolved.resolved());
    var prior = entries.remove(key);
    if (prior != null) bytes -= prior.size();
    entries.put(key, new Entry(pair, nanos.getAsLong(), size));
    bytes += size;
    while (entries.size() > LIMIT || bytes > MAX_BYTES)
      bytes -= entries.remove(entries.keySet().iterator().next()).size();
  }
}
