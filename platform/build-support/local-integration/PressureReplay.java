package io.gewu.platform.worker.commit;

import io.gewu.platform.control.application.PressureDeliveryProbe;
import java.nio.file.Path;

/** 复用 Worker 的独立回环 Kafka，禁止连接共享集群。 */
public final class PressureReplay {
  public static void main(String[] args) throws Exception {
    var probe = new PressureDeliveryProbe(Path.of(args[0]), Path.of(args[1]));
    try (var broker = new JournalBroker()) {
      broker.start();
      probe.execute(broker.port, broker.clusterId, Integer.parseInt(args[2]));
    }
  }
}
