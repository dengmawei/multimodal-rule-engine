package io.gewu.platform.control.persistence;

import io.gewu.platform.control.domain.TimeExecution.Material;
import io.gewu.platform.control.domain.TimeExecution.VerifiedFrame;
import java.util.LinkedHashMap;
import java.util.Map;

/** 只缓存数据库已读出的帧解码结果。并发调用仍须独立读取权威材料。 */
final class VerifiedTimeFrames {
  private final int maxEntries;
  private final long maxPayloadCharacters;
  private final Map<Material, VerifiedFrame> recent = new LinkedHashMap<>(16, 0.75f, true);
  private long retainedPayloadCharacters;

  VerifiedTimeFrames(int maxEntries, long maxPayloadCharacters) {
    this.maxEntries = maxEntries;
    this.maxPayloadCharacters = maxPayloadCharacters;
  }

  VerifiedFrame verify(Material row) {
    synchronized (recent) {
      var hit = recent.get(row);
      if (hit != null) return hit;
    }
    var decoded = row.verify();
    int characters = row.payload().length();
    if (characters > maxPayloadCharacters) return decoded;

    synchronized (recent) {
      var hit = recent.get(row);
      if (hit != null) return hit;
      // 用整行作为键。分支、索引或原始 payload 有任一差异时必须重新校验。
      recent.put(row, decoded);
      retainedPayloadCharacters += characters;
      var oldest = recent.keySet().iterator();
      while (recent.size() > maxEntries || retainedPayloadCharacters > maxPayloadCharacters) {
        retainedPayloadCharacters -= oldest.next().payload().length();
        oldest.remove();
      }
    }
    return decoded;
  }
}
