package io.gewu.platform.worker.ingress.backup;

import io.gewu.platform.contracts.SourceCatalog.Offset;
import java.util.Map;

/** 只接收原始位置和可逆编码的 Kafka value。无规则、采样、执行和交付入口。 */
@FunctionalInterface
interface RawArchive {
  void save(Map<Offset, String> values);

  final class Conflict extends IllegalStateException {
    Conflict(Offset offset) {
      super("RAW_POSITION_CONFLICT partition=" + offset.partition() + " offset=" + offset.position());
    }
  }
}
