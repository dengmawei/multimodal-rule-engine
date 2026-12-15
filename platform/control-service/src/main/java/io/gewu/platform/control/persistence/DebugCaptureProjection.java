package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.*;
import io.gewu.platform.plan.*;
import java.util.*;

/** 原投递及同一投递中的有序输出序号确定效果身份。只对返回的样本做字段授权投影。 */
final class DebugCaptureProjection {
  private final String scope;
  private final int limit;
  private final SampleResultPolicy policy;
  private final List<DebugRun.Effect> effects = new ArrayList<>();
  private final Map<String,Integer> positions = new HashMap<>();
  private long total;

  DebugCaptureProjection(String scope, int limit, SampleResultPolicy policy) {
    this.scope = scope;
    this.limit = limit;
    this.policy = policy;
  }

  void add(String delivery, List<String> events) {
    for (var event : events) {
      int position = positions.merge(delivery,1,Integer::sum);
      total++;
      if (effects.size() < limit) {
        var id = SampleRound.hash(WorkerPreparationCodec.write(List.of("strict-debug-capture",scope,delivery,position)));
        effects.add(new DebugRun.Effect(id,null,null,policy.projectPayload(event)));
      }
    }
  }

  StrictAsync.Captures results() { return new StrictAsync.Captures(total,effects); }
}
