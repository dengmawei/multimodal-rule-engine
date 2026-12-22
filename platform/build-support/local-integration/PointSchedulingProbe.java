package io.gewu.platform.control.application;

import com.sun.net.httpserver.HttpServer;
import io.gewu.platform.contracts.*;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.PartitionCommit.*;
import io.gewu.platform.plan.ResultDelivery.*;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 两个真实回环 HTTP 目标，共用冻结帧和内存日志。只替换从基线提交提取的调度类。 */
public final class PointSchedulingProbe {
  private final Identity a = new Identity("A"), b = new Identity("B");
  private final byte[] body = "original".getBytes(UTF_8);
  private final PackageDigest digest = PackageDigest.ofBytes(body);
  private final List<Target> targets = List.of(new Target(a, new Revision("7")), new Target(b, new Revision("7")));
  private final Map<Target, PartitionDelivery.Sink> sinks = new HashMap<>();
  private final List<HttpServer> servers = new ArrayList<>();
  private final AtomicLong time = new AtomicLong();
  private final CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1);
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final List<PartitionCoordinator.Entry> journal = new ArrayList<>();

  private static void check(boolean ok) {
    if (!ok) throw new AssertionError();
  }

  private void bind(Target target) throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    servers.add(server);
    String name = target.targetId().value();
    server.createContext("/effects/", exchange -> {
      try (exchange) {
        String effect = exchange.getRequestURI().getPath().substring(9);
        String method = exchange.getRequestMethod();
        String attempt = exchange.getRequestHeaders().getFirst("X-Gewu-Attempt-Id");
        requests.add(time.get() + " " + name + " " + method + " " + effect + " " + Objects.toString(attempt, "-"));
        if (method.equals("PUT")) check(Arrays.equals(body, exchange.getRequestBody().readAllBytes()));
        if (name.equals("A") && time.get() == 0) {
          blocked.countDown();
          try {
            check(release.await(20, TimeUnit.SECONDS));
          } catch (InterruptedException error) {
            throw new AssertionError(error);
          }
        }
        if (name.equals("A") && time.get() < 2_000_000_000L) {
          exchange.sendResponseHeaders(503, -1);
          return;
        }
        byte[] receipt = String.format(
            "{\"targetId\":\"%s\",\"effectId\":\"%s\",\"payloadDigest\":\"%s\",\"receiptId\":\"receipt\"}",
            name, effect, digest.value()).getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, receipt.length);
        exchange.getResponseBody().write(receipt);
      }
    });
    server.start();
    sinks.put(target, new HttpResultSink(target, "http://127.0.0.1:" + server.getAddress().getPort(),
        UUID.randomUUID().toString(), Duration.ofSeconds(30)));
  }

  private void compare(boolean serial) throws Exception {
    var partition = new Partition(a, b, a, b, a);
    var start = new Boundary(partition, 0, 20, digest);
    var input = new Input(20, 21, new Trigger(a, 0, 700, b, a), digest);
    var control = new PartitionCoordinator(start, new PartitionCoordinator.Access() {
      public boolean canRead(Identity worker, Partition key) { return partition.equals(key); }
      public boolean canWrite(Identity worker, Permit permit) { return true; }
      public Input accepted(Boundary head) { return input; }
    }, new PartitionCoordinator.Journal() {
      public void recover(Consumer<PartitionCoordinator.Entry> reader) { journal.forEach(reader); }
      public void append(PartitionCoordinator.Entry entry, Runnable check) { check.run(); journal.add(entry); }
      public void close() {}
    });
    var permit = control.assign(0, start, a).permit();
    var outputs = new ArrayList<PartitionUpdate.Output>();
    var encoded = PartitionUpdate.encode(body);
    for (int n = 0; n < 2; n++) {
      var result = new Result(a, b, a, input.trigger(), b, n);
      for (var target : targets) {
        outputs.add(new PartitionUpdate.Output(new ResultDelivery(result, target, digest), encoded));
      }
    }
    control.submit(a, new PartitionUpdate(input, encoded, encoded, outputs).prepare(permit, start));

    var previous = new BaselineDelivery(time::get);
    var pool = Executors.newSingleThreadExecutor();
    try (var pump = new PointDelivery(time::get, 2, 2)) {
      Runnable old = () -> previous.drain(List.of(control), targets, sinks, 2, () -> {});
      var done = new CountDownLatch(2);
      var work = targets.stream().map(target -> {
        var key = new PointDelivery.Key("graph", target.targetId());
        return new PointDelivery.Work(key, () -> {
          pump.drain(key, List.of(control), sinks, 2, () -> {}, () -> {});
          done.countDown();
        });
      }).toList();
      var future = pool.submit(() -> {
        if (serial) old.run();
        else {
          pump.schedule(work.subList(0, 1));
          check(blocked.await(15, TimeUnit.SECONDS));
          pump.schedule(work);
          check(done.await(20, TimeUnit.SECONDS));
        }
        return true;
      });
      check(blocked.await(15, TimeUnit.SECONDS));
      if (!serial) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (control.outstanding(b) > 0 && System.nanoTime() < deadline) Thread.sleep(5);
      }
      check(control.outstanding(a) == 2 && control.outstanding(b) == (serial ? 2 : 0));
      System.out.println((serial ? "before" : "after") + " | A blocked | B confirmed " + (2-control.outstanding(b)));
      release.countDown();
      check(future.get(20, TimeUnit.SECONDS));
      for (long now : List.of(999_999_999L, 1_000_000_000L, 2_000_000_000L)) {
        time.set(now);
        if (serial) old.run();
        else pump.drain(new PointDelivery.Key("graph", a), List.of(control), sinks, 2, () -> {}, () -> {});
      }
      requests.forEach(System.out::println);
      check(control.observe().outstanding() == 0 && requests.size() == 6);
      for (int i = 0; i < 4; i++) {
        var delivery = outputs.get(i).delivery();
        var attempt = new Attempt(delivery.target(), delivery.effectId(), digest, 1);
        var changes = journal.stream().map(PartitionCoordinator.Entry::delivery)
            .filter(d -> d != null && d.attempt().equals(attempt)).toList();
        check(changes.size() == 2 && changes.get(0).reply() == null
            && changes.get(1).reply().finding() == PartitionDelivery.Finding.APPLIED);
        String put = (i == 2 ? "2000000000" : "0") + " " + delivery.target().targetId().value()
            + " PUT " + delivery.effectId().value() + " " + attempt.attemptId().value();
        check(requests.get(new int[]{0, 1, 5, 2}[i]).equals(put));
      }
      String lookup = " A GET " + outputs.get(0).delivery().effectId().value() + " -";
      check(requests.get(3).equals("1000000000" + lookup) && requests.get(4).equals("2000000000" + lookup));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  public static void main(String[] args) throws Exception {
    for (boolean serial : List.of(true, false)) {
      var probe = new PointSchedulingProbe();
      try {
        for (var target : probe.targets) probe.bind(target);
        probe.compare(serial);
      } finally {
        probe.servers.forEach(server -> server.stop(0));
      }
    }
  }
}
