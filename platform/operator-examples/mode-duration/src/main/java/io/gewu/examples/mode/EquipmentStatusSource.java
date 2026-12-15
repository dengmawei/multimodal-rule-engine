package io.gewu.examples.mode;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Set;

/** 有界运行冻结本次设备。来源信封、完整修订和水位线由宿主负责接管。 */
public final class EquipmentStatusSource {
  private EquipmentStatusSource() {}

  public static final class Planner extends ModePlanner {
    public Planner() { super(null, ModeContracts.SNAPSHOT, Set.of("deviceId"), false); }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) { return ModeOperator.CONNECTOR; }
  }
}
