package io.gewu.platform.contracts;

import io.gewu.platform.contracts.DataStreamContract.RecordPosition;
import io.gewu.platform.contracts.SourceCatalog.DeviceKey;
import io.gewu.platform.contracts.SourceCatalog.Offset;
import io.gewu.platform.contracts.SourceCatalog.Source;
import java.util.*;

/** 一次输入结算的采样组。未齐的组也要随状态提交，不能据此发布业务结果。 */
public record SamplingEvent(int formatVersion, Rule rule, List<Report> reports) {
  public enum Policy { PER_REPORT, COMPLETE_AT_TIME }

  /** 原位置用于重读查重，解析声明和原文摘要只用于核对同一位置的材料。 */
  public record Report(
      RecordPosition position, Identity deviceId, long timestampMillis,
      Set<Identity> points, PackageDigest payloadDigest) {
    public Report {
      Checks.required(position, "position");
      Checks.required(deviceId, "deviceId");
      Checks.required(payloadDigest, "payloadDigest");
      points = Set.copyOf(points);
      if (points.isEmpty()) throw new PointContractException("/points", "POINTS_REQUIRED");
    }

    public Offset offset() {
      return new Offset(Source.of(position.stream()), position.partition(), position.position());
    }
  }

  /** 宿主按冻结绑定选定设备、计算对象和参与点，不根据同刻或同值猜测配对策略。 */
  public record Rule(DeviceKey device, Identity subjectId, Policy policy, Set<Identity> requiredPoints) {
    public Rule {
      Checks.required(device, "device");
      Checks.required(subjectId, "subjectId");
      Checks.required(policy, "policy");
      requiredPoints = Set.copyOf(requiredPoints);
      if (requiredPoints.isEmpty())
        throw new PointContractException("/requiredPoints", "POINTS_REQUIRED");
    }

    /**
     * original 来自本运行、节点和对象下按原位置查到的已提交记录，waiting 来自同刻未齐状态。
     * 仅在权威查证确实不存在时传空。返回空表示已结算，不能重复推进或重新触发。
     */
    public Optional<SamplingEvent> accept(
        Report incoming, Optional<Report> original, Optional<SamplingEvent> waiting) {
      requireMember(incoming, "/incoming");
      if (original.isPresent()) {
        if (!original.get().equals(incoming))
          throw new PointContractException("/incoming", "REPORT_CONFLICT");
        return Optional.empty();
      }

      var members = new ArrayList<Report>();
      if (waiting.isPresent()) {
        var previous = waiting.get();
        if (!equals(previous.rule()) || previous.triggersCalculation())
          throw new PointContractException("/waiting", "INVALID_PENDING_GROUP");
        members.addAll(previous.reports());
      }
      members.add(incoming);
      return Optional.of(new SamplingEvent(1, this, members));
    }

    private void requireMember(Report report, String path) {
      if (!device.source().equals(report.offset().source()) || !device.deviceId().equals(report.deviceId()))
        throw new PointContractException(path, "DEVICE_MISMATCH");
      if (Collections.disjoint(requiredPoints, report.points()))
        throw new PointContractException(path + "/points", "NO_MATCHING_POINT");
    }
  }

  public SamplingEvent {
    if (formatVersion != 1) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
    Checks.required(rule, "rule");
    reports = List.copyOf(reports);
    if (reports.isEmpty() || (rule.policy() == Policy.PER_REPORT && reports.size() != 1))
      throw new PointContractException("/reports", "INVALID_REPORT_COUNT");

    var offsets = new HashSet<Offset>();
    var seen = new HashSet<Identity>();
    for (int i = 0; i < reports.size(); i++) {
      var report = reports.get(i);
      var path = "/reports/" + i;
      rule.requireMember(report, path);
      if (!offsets.add(report.offset()))
        throw new PointContractException(path, "DUPLICATE_OFFSET");
      if (report.timestampMillis() != reports.get(0).timestampMillis())
        throw new PointContractException(path + "/timestampMillis", "TIME_MISMATCH");

      // 同刻有多个未配对的同点读数时无法唯一归组，拒绝覆盖旧值。
      for (var point : report.points()) {
        if (rule.requiredPoints().contains(point) && !seen.add(point))
          throw new PointContractException(path + "/points", "AMBIGUOUS_POINT");
      }
    }
    reports = reports.stream().sorted(Comparator
        .comparingInt((Report r) -> r.position().partition())
        .thenComparingLong(r -> r.position().position())).toList();
  }

  public boolean triggersCalculation() {
    if (rule.policy() == Policy.PER_REPORT) return true;
    var missing = new HashSet<>(rule.requiredPoints());
    for (var report : reports) missing.removeAll(report.points());
    return missing.isEmpty();
  }
}
