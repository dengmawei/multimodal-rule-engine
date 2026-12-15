package io.gewu.platform.json;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.sdk.ResolvedNode;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.Map;

/** 复用公共值标签与精确数字编码，将完整解析节点写入平台内部计划。 */
public final class ResolvedNodeJson {
  private ResolvedNodeJson() {}

  public static String write(ResolvedNode node) {
    return JsonSupport.write(RecordWire.writeStable(node));
  }

  public static ResolvedNode read(String json) {
    return PlanningWire.decode(json, ResolvedNode.class);
  }

  /** 资源描述只进入显式支持阶段交换的新版本持久计划。 */
  public record StageExchangeNode(ResolvedNode resolved, Map<Identity, ResourceSnapshot> resources) {}

  public static String writeStageExchange(StageExchangeNode node) {
    return JsonSupport.write(RecordWire.writeStable(node));
  }

  public static StageExchangeNode readStageExchange(String json) {
    return PlanningWire.decode(json, StageExchangeNode.class);
  }
}
