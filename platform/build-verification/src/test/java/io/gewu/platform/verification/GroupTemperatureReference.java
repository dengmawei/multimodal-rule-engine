package io.gewu.platform.verification;

import java.math.BigDecimal;
import java.util.*;

/** G1 样本的独立复算。只读原始报文、绑定和场景，不读取预期表或平台计算结果。 */
final class GroupTemperatureReference {
  record Sample(String deviceId, long timestamp, Map<String, Integer> properties) {}

  record Binding(String deviceId, String field) {
    int temperature(Sample sample) {
      if (!field.startsWith("properties.")) throw new IllegalArgumentException(field);
      return sample.properties().get(field.substring("properties.".length()));
    }
  }

  record Assets(String groupId, Map<String, Binding> pumps) {}

  record Scenarios(List<Integer> positionByLine, List<Branch> branches) {}

  record Branch(
      String name, List<Integer> arrivals, Integer loseAckOnDelivery, Integer activateV4After) {}

  record Reading(int celsius, long timestamp) {
    boolean validAt(long now) {
      long age = now - timestamp;
      return age >= 0 && age < 15_000;
    }
  }

  record Step(
      String branch, int position, String version, String outcome,
      long now, Reading p101, Reading p102, List<String> effects) {
    String csv() {
      return String.join(",", branch, Integer.toString(position), version, outcome,
          columns(p101), columns(p102), effects.isEmpty() ? "-" : String.join("|", effects));
    }

    private String columns(Reading reading) {
      return reading == null ? "-,-" : reading.celsius() + "," + (now - reading.timestamp());
    }
  }

  /** 目标已生效但回执丢失时，重试沿用相同的目标和来源位置。幂等范围限于本分支。 */
  private record Delivery(String target, int position) {}

  static List<Step> calculate(Assets assets, Map<Integer, Sample> samples, Branch branch) {
    var latest = new HashMap<String, Reading>();
    var seen = new HashSet<Integer>();
    var applied = new HashSet<Delivery>();
    var steps = new ArrayList<Step>();
    int deliveryNumber = 0;
    String version = "V3";

    for (int position : branch.arrivals()) {
      Sample sample = Objects.requireNonNull(samples.get(position), "未知位置 " + position);
      long now = sample.timestamp();
      boolean replay = !seen.add(position);

      // 按到达顺序覆盖泵读数。重读同一位置不刷新状态，同值的新位置仍参与计算。
      if (!replay) {
        assets.pumps().forEach((pump, binding) -> {
          if (binding.deviceId().equals(sample.deviceId())) {
            latest.put(pump, new Reading(binding.temperature(sample), now));
          }
        });
      }

      Reading p101 = latest.get("P101");
      Reading p102 = latest.get("P102");
      String outcome;
      List<String> effects = List.of();
      if (replay) {
        outcome = "REPLAY";
      } else if (latest.size() < assets.pumps().size()) {
        outcome = "MISSING";
      } else if (!latest.values().stream().allMatch(reading -> reading.validAt(now))) {
        outcome = "EXPIRED";
      } else {
        // 每台泵只贡献最近的一条，失效时等待全员补齐，保留本次更新。
        long sum = latest.values().stream().mapToLong(Reading::celsius).sum();
        String mean = BigDecimal.valueOf(sum).divide(BigDecimal.valueOf(latest.size())).toPlainString();
        var targets = version.equals("V3") ? List.of("A") : List.of("A", "B");
        var deliveries = targets.stream().map(target -> new Delivery(target, position)).toList();
        effects = deliver(deliveries, applied, mean);

        deliveryNumber++;
        if (Objects.equals(deliveryNumber, branch.loseAckOnDelivery())) {
          steps.add(new Step(branch.name(), position, version, "ACK_LOST", now, p101, p102, effects));
          effects = deliver(deliveries, applied, mean);
          outcome = "RETRY";
        } else {
          outcome = "DELIVERED";
        }
      }
      steps.add(new Step(branch.name(), position, version, outcome, now, p101, p102, effects));

      // 约定此位置各阶段已完成，下一位置才启用 B，继续使用原有泵读数。
      if (Objects.equals(position, branch.activateV4After())) version = "V4";
    }
    return steps;
  }

  private static List<String> deliver(
      List<Delivery> deliveries, Set<Delivery> applied, String mean) {
    return deliveries.stream()
        .filter(applied::add)
        .map(delivery -> delivery.target() + "=" + mean)
        .toList();
  }
}
