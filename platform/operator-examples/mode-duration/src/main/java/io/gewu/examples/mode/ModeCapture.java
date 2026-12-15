package io.gewu.examples.mode;

import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.Set;

/** 工况报告走宿主的持久捕获端。 */
public final class ModeCapture {
  private ModeCapture() {}

  public static final class Planner extends ModePlanner {
    public Planner() { super(ModeContracts.REPORT, null, Set.of(), false); }
  }

  public static final class Factory implements OperatorFactory {
    @Override public Operator create(ResolvedNode node, OperatorContext context) { return ModeOperator.CONNECTOR; }
  }
}
