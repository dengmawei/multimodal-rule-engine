package io.gewu.platform.sdk;

import io.gewu.platform.contracts.OutputRecord;

/**
 * Callback-scoped output intent. Host validates port/contract and assigns transport identity at
 * commit.
 */
public interface OutputCollector {
  void emit(String outputPortId, OutputRecord value);
}
