import io.gewu.platform.plan.SamplingChannel;

/** 用候选的正式存储契约定位一次接管边界。拒绝是待接线项，不能累加多个独立运行冒充持续运行。 */
class ChannelAdmission {
  static void probe(String name, int records) {
    try {
      var storage = new SamplingChannel.Storage(
          "lab", "run", "sha256:" + "a".repeat(64), "cluster", "source", 0, 0,
          "journal", "instance", 15000, null, records, 16777216);
      System.out.println(name + " " + storage.maxRecords() + " admitted");
    } catch (IllegalArgumentException e) {
      if (!"INVALID_CHANNEL".equals(e.getMessage()) || records <= 32) throw e;
      System.out.println(name + " " + records + " blocked " + e.getMessage());
    }
  }

  public static void main(String[] args) {
    probe("control", 32);
    probe("boundary", 33);
    probe("shared", 48 + 2);
    probe("single", 5000 * 10);
    probe("mixed", 5000 * 62);
  }
}
