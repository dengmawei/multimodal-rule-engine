package io.gewu.platform.worker.ingress;

import static org.junit.jupiter.api.Assertions.*;

/** 供下游联验走真实入口的接管和重读校验，原报文及来源位置由测试指定。 */
public final class SharedSample {
  private SharedSample() {}

  public static void commitAndReplay(IngressRun run, int partition, long offset, String raw) {
    var request = run.request(partition);
    var read = new SharedIngress.Read(request.cursor(), offset, raw);
    assertTrue(request.commit(read, batch -> {}));
    assertFalse(run.request(partition).commit(read, batch -> fail()));
  }
}
