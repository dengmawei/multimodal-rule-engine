package io.gewu.platform.contracts;

/** 新运行协议的封闭消息集。旧事件与回执保持原版本，禁止补默认值改写为新帧。 */
public sealed interface RuntimeMessage
    permits RuntimeWindow, RuntimeWindow.Reading, RuntimeCommit, RuntimeCommit.Lookup,
        RuntimeCommit.Transfer, RuntimeDelivery {
  int VERSION = 2;
  int formatVersion();

  static void requireVersion(int version) {
    if (version != VERSION) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
  }
}
