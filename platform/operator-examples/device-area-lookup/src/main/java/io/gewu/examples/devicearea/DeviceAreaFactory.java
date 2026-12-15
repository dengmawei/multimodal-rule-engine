package io.gewu.examples.devicearea;

import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.sdk.*;

public final class DeviceAreaFactory implements OperatorFactory {
  @Override
  public Operator create(ResolvedNode node, OperatorContext context) {
    var revision = (PublicValue.TextValue) node.canonicalConfig().field(DeviceAreaPlanner.REVISION).value();
    // 轮次开始后才向宿主取得当前 Unit 的受控入口。
    return new DeviceAreaOperator(revision.value(),
        (operation, parameters, continuation) -> context.async().request(operation, parameters, continuation),
        new PublicValue.BooleanValue(true).equals(node.canonicalConfig().value().values().get("auditAfterLookup"))
            ? context : null);
  }
}
