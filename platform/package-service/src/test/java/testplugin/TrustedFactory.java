package testplugin;

import io.gewu.platform.sdk.*;

/** Reviewed T04 fixture; it creates no business operator in constructor. */
public class TrustedFactory implements OperatorFactory {
  public TrustedFactory() {}

  public Operator create(ResolvedNode node, OperatorContext context) {
    throw new AssertionError("MUST_NOT_CALL");
  }
}
