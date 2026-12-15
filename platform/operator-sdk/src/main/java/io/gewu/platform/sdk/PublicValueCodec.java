package io.gewu.platform.sdk;

import io.gewu.platform.contracts.PublicValue;

/** 随包纯函数，独立于业务对象。实现须可并发调用，每次编码返回独占的字节快照。 */
public interface PublicValueCodec {
  byte[] encode(PublicValue value);
  PublicValue decode(byte[] encoded);
}
