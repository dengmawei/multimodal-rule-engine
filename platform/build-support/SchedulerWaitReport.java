import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import jdk.jfr.consumer.RecordingFile;

/** 仅导出 Kafka 三个调度线程等待下一轮的时间。数据库、网络及其他线程的等待不计入。 */
class SchedulerWaitReport {
  public static void main(String[] args) throws Exception {
    if (args.length != 1) throw new IllegalArgumentException("需要控制服务的 JFR 文件");
    var threads = Set.of("kafka-input-run", "kafka-time-execution", "kafka-target-delivery");
    var waits = new TreeMap<String, List<Long>>();
    try (var recording = new RecordingFile(Path.of(args[0]))) {
      while (recording.hasMoreEvents()) {
        var event = recording.readEvent();
        if (!event.getEventType().getName().equals("jdk.ThreadPark") || event.getStackTrace() == null) continue;
        var name = event.getThread().getJavaName();
        if (name == null || !threads.contains(name)) continue;

        boolean scheduled = event.getStackTrace().getFrames().stream().anyMatch(frame ->
            frame.getMethod().getName().equals("take") && frame.getMethod().getType().getName()
                .equals("java.util.concurrent.ScheduledThreadPoolExecutor$DelayedWorkQueue"));
        if (scheduled) waits.computeIfAbsent(name, ignored -> new ArrayList<>()).add(event.getDuration().toNanos());
      }
    }
    if (!waits.keySet().equals(threads)) throw new IllegalStateException("缺少调度等待样本，不能按零耗时处理");

    System.out.println("thread\tcount\ttotalMs\tmedianMs\tp95Ms");
    waits.forEach((name, samples) -> {
      samples.sort(null);
      int n = samples.size();
      long total = samples.stream().mapToLong(Long::longValue).sum();
      System.out.printf(Locale.ROOT, "%s\t%d\t%.3f\t%.3f\t%.3f%n", name, n, total / 1e6,
          samples.get((n - 1) / 2) / 1e6, samples.get((int) Math.ceil(n * 0.95) - 1) / 1e6);
    });
  }
}
