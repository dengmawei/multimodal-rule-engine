package io.gewu.platform.control.application;

import io.gewu.platform.plan.BackupObservation;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;

/** 两个通道分别取证。刷新只读快照，绝不能用元数据请求时间延长正式接收的有效期。 */
public final class SourceObservation {
  private final BiFunction<String, String, Long> reception;
  private final String owner;
  private final Function<BackupObservation.Query, BackupObservation> backup;

  public SourceObservation(BiFunction<String, String, Long> reception, String owner,
                           Function<BackupObservation.Query, BackupObservation> backup) {
    this.reception = reception;
    this.owner = owner;
    this.backup = backup;
  }

  /** 按部署登记的固定备份宿主取独立原回执。失联、错配和未来时刻都不能充当正常或关闭。 */
  BackupObservation backup(String space, String instance) {
    if (backup == null) return null;
    var query = new BackupObservation.Query(owner, space, instance);
    try {
      var report = backup.apply(query);
      return report != null && query.equals(report.query()) && report.observedAt() <= System.currentTimeMillis()
          ? report : null;
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(SourceObservation.class).warn("BACKUP_OBSERVATION_UNAVAILABLE");
      return null;
    }
  }

  public Map<String, Object> read(String space, String instance) {
    var channels = new LinkedHashMap<String, Object>();
    var report = backup(space, instance);
    if (report != null) {
      var channel = channel(report.state().name(), report.observedAt(), 120_000);
      if (report.committedAt() != null) channel.put("committedAtMillis", report.committedAt().toString());
      channels.put("backup", channel);
    }

    var at = reception.apply(space, instance);
    if (at != null) channels.put("reception", channel("RECEIVING", at, 60_000));
    if (channels.isEmpty()) return Map.of();

    channels.put("formatVersion", 1);
    channels.put("source", Map.of("spaceId", space, "sourceInstanceId", instance));
    return Map.copyOf(channels);
  }

  private static Map<String, String> channel(String state, long at, long validity) {
    var result = new LinkedHashMap<String, String>();
    result.put("state", state);
    result.put("observedAtMillis", Long.toString(at));
    result.put("validUntilMillis", Long.toString(Math.addExact(at, validity)));
    return result;
  }
}
