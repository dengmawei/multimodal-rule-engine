package io.gewu.platform.sdk;

/** May be shared by a package; constructor must not acquire business-lifecycle resources. */
public interface OperatorFactory {
  Operator create(ResolvedNode node, OperatorContext context);
}
