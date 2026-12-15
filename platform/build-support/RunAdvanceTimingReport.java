import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** 从受控 JFR 读取运行事务数据，按线程、动作和正常返回情况聚合。 */
class RunAdvanceTimingReport {
  public static void main(String[] args) throws Exception {
    if (args.length != 1) throw new IllegalArgumentException("Expected one JFR path");

    Map<String, List<RecordedEvent>> samples = new TreeMap<>();
    long excluded = 0;
    try (var recording = new RecordingFile(Path.of(args[0]))) {
      while (recording.hasMoreEvents()) {
        var event = recording.readEvent();
        if (!event.getEventType().getName().equals("io.gewu.RunAdvance")) continue;
        if (!event.getBoolean("newTransaction") || !event.getBoolean("lockReadCompleted")
            || !event.getBoolean("rowFound")) {
          excluded++;
          continue;
        }

        var key = String.join("\t", event.getThread().getJavaName(), event.getString("operation"),
            event.getBoolean("returnedNormally") ? "RETURNED" : "FAILED");
        samples.computeIfAbsent(key, ignored -> new ArrayList<>()).add(event);
      }
    }
    if (samples.isEmpty()) throw new IllegalStateException("No eligible run transaction events");

    System.out.println("thread\toperation\toutcome\tcount"
        + "\tlockingReadTotalMs\tlockingReadP95Ms\tbodyTotalMs\tbodyP95Ms"
        + "\tcompletionTotalMs\tcompletionP95Ms\tafterReadTotalMs\tafterReadP95Ms");
    for (var entry : samples.entrySet()) {
      var events = entry.getValue();
      var locking = events.stream().mapToLong(event -> event.getLong("lockingReadNanos")).sorted().toArray();
      var body = events.stream().mapToLong(event -> event.getLong("bodyNanos")).sorted().toArray();
      var completion = events.stream().mapToLong(event -> event.getLong("completionNanos")).sorted().toArray();
      var afterRead = events.stream().mapToLong(event ->
          Math.addExact(event.getLong("bodyNanos"), event.getLong("completionNanos"))).sorted().toArray();
      System.out.printf(Locale.ROOT, "%s\t%d%s%s%s%s%n", entry.getKey(), events.size(),
          columns(locking), columns(body), columns(completion), columns(afterRead));
    }
    System.err.printf(Locale.ROOT, "Excluded events without an established outer row-lock boundary: %d%n", excluded);
  }

  private static String columns(long[] values) {
    long total = 0;
    for (long value : values) total = Math.addExact(total, value);
    int p95 = (int) Math.ceil(values.length * 0.95) - 1;
    return String.format(Locale.ROOT, "\t%.3f\t%.3f", total / 1_000_000.0, values[p95] / 1_000_000.0);
  }
}
