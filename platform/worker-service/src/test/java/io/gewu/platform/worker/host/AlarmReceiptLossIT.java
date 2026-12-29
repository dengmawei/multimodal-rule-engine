package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.worker.commit.*;
import io.gewu.platform.worker.ingress.AlarmIngress;
import io.gewu.platform.worker.ingress.BranchTimeline.Frame;
import io.gewu.platform.worker.ingress.PumpTestTimeline;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.gewu.platform.worker.host.SamplingGraphFixture.id;
import static org.junit.jupiter.api.Assertions.*;

/** 原图只做内部交换和审计。独立测试消费者从告警原批取字节，不向旧图附加交付权。 */
class AlarmReceiptLossIT {
  @Test void missingTriggerReceiptDoesNotStopCounting(@TempDir Path root) throws Exception {
    try (var kafka = new SchedulerKafka()) {
      kafka.start();
      for (var mode : List.of("local", "external")) {
        var dir = Files.createDirectory(root.resolve(mode));
        exercise(kafka, dir, new OriginalPumpReports(mode, dir));
      }
    }
  }

  private void exercise(SchedulerKafka kafka, Path root, OriginalPumpReports input) throws Exception {
    try (var graph = new AlarmGraphFixture(root, input.temperature, "alarm-" + input.mode)) {
      var request = graph.request;
      var command = request.command();
      var plan = command.plan();
      assertEquals(List.of(new ExecutionPlan.TerminalSpec(new ExecutionPlan.PortRef(id("count"), id("out")),
          ExecutionPlan.TerminalMode.DISCARD_AUDITED)), plan.terminals());
      var client = new PackageMaterialClient("http://127.0.0.1:" + graph.server.getAddress().getPort(),
          UUID.randomUUID().toString(), Duration.ofSeconds(10));
      var layout = request.compile(AlarmGraphFixture.AVAILABLE).partitions();
      var archive = new RuntimeArchive(Files.createDirectory(root.resolve("archive")), WorkerPreparationCodec.MAX_BYTES);
      var group = new BusinessKey(id("groups"), input.temperature.ref().groupId());
      var run = id(command.runScope());
      var timeline = new PumpTestTimeline(input.temperature, input.partition, input.mode.equals("local") ? 1 : 801,
          input.base, input.ttl, id("hourly"), run);

      try (var packages = EventPackages.load(root, client, request.host().sdkDigest(), command, plan);
           var stages = new Stages()) {
        for (int i = 0; i < AlarmPlan.IDS.size(); i++) {
          var node = packages.node(i);
          var part = new Partition(request.ref().spaceId(), run, request.version(), node.nodeId(),
              layout.partition(node.nodeId(), group));
          var log = new AlarmTestLog(kafka, archive, part, request.format(), request.fingerprint(), false);
          stages.logs.add(log);
          var next = i == 4 ? null : packages.node(i + 1).nodeId();
          stages.parts.add(new EventPartition(log.journal, archive, layout, request.fingerprint(), node, next,
              group.value()));
          if (i >= 2) stages.hosts.add(host(i, packages, request, part, timeline));
        }

        var alarm = stages.parts.get(2);
        var parser = new AlarmSource(input.temperature, packages, stages.parts.get(0), group);
        try (var delivery = new AlarmReceiptProbe(kafka, root, alarm, request)) {
          int index = 0;
          int reports = 0;
          int steps = 0;
          var actions = input.sample.required("actions");
          for (var stop : PumpTestTimeline.STOPS) {
            while (reports < stop.count()) {
              var row = actions.get(index++);
              assertEquals(index, row.required("order").intValue());
              assertEquals("s" + ++reports, row.required("id").stringValue());
              assertEquals(reports <= 24 ? 0 : reports <= 42 ? 1 : 2, alarm.outputs().size());
              var frames = timeline.sample(input.original(row), input.base + row.required("at").longValue() * 1000);
              var data = frames.stream().filter(f -> f.branchId().equals(timeline.alarm.branchId())).findFirst()
                  .orElseThrow();
              parser.take(new AlarmIngress.Taken(data, null), false);
            }

            // 控制行只用于核对次序。进度由测试时钟逐设备给出，不生成 AlarmChannel.Mark。
            var expected = switch (stop.count()) {
              case 24 -> List.of("progress", "coverage", "timer");
              case 42 -> List.of("timer");
              case 48 -> List.of("progress", "coverage");
              case 50 -> List.of("expire");
              default -> throw new AssertionError(stop);
            };
            for (var action : expected) {
              var row = actions.get(index++);
              assertEquals(index, row.required("order").intValue());
              assertEquals(action, row.required("action").stringValue());
              assertEquals(stop.seconds(), row.required("at").longValue());
            }
            var progress = timeline.progress(stop);
            parser.take(new AlarmIngress.Taken(progress.get(0), null), false);
            assertEquals(steps, alarm.size());
            var marker = progress.get(1);
            assertNotNull(marker.marker());
            parser.take(new AlarmIngress.Taken(marker, null), false);
            stages.forward(request, packages, group, marker, steps++);
            assertEquals(reports, stages.parts.get(1).outputs().size());

            int transitions = Math.min(2, steps);
            assertEquals(transitions, alarm.outputs().size());
            stages.counted(archive, transitions);
            if (steps == 1) delivery.loseTrigger(input.base);
            if (steps == 2) delivery.queueRecovery(input.base);
          }
          assertEquals(57, index);
          assertEquals(actions.size(), index);
          assertEquals(50, reports);
          assertEquals(0, alarm.state.timers());
          var heads = stages.logs.stream().map(l -> l.journal.current().head()).toList();
          delivery.resolve(input.mode);
          assertEquals(heads, stages.logs.stream().map(l -> l.journal.current().head()).toList());
          stages.counted(archive, 2);
        }
      }
    }
  }

  static ManagedTimeHost host(int index, EventPackages packages, AlarmChannel.Reserve request,
                               Partition part, PumpTestTimeline timeline) {
    return host(index, packages, request, part, timeline.alarm);
  }

  static ManagedTimeHost host(int index, EventPackages packages, AlarmChannel.Reserve request,
                              Partition part, io.gewu.platform.plan.IngressBranch branch) {
    var capacity = request.capacity();
    var limits = new ManagedTimeHost.Limits(1, 32, capacity.partitionBytes(), Long.MAX_VALUE,
        Math.toIntExact(capacity.partitionTimers()), 4096, 1024);
    var config = packages.node(4).canonicalConfig().value().values();
    assertEquals(new TextValue(branch.branchId().value()), config.get("branch"));
    var window = ((ObjectValue) config.get("window")).values();
    long begin = Long.parseLong(((TextValue) window.get("startMillis")).value());
    long width = Long.parseLong(((TextValue) window.get("endMillis")).value()) - begin;
    assertEquals(3600000, width);
    var route = new ManagedTimeHost.Route(branch, ManagedTimeHost.Mode.ORDERED,
        List.of(part.stageId()), at -> {
          long anchor = at - Math.floorMod(at - begin, width);
          return new RuntimeWindow(2, branch.branchId(), anchor, anchor + width, branch.policy(),
              branch.progress(), null, null);
        });
    return new ManagedTimeHost(part, limits, request.target().capabilities(),
        List.of(packages.binding(index, request.assets())), List.of(route));
  }

  /** 隔离编排只替代 AlarmPump 的循环与信封装配。每一跳都要查证真实原批，映射来源不可自行填入。 */
  static class Stages implements AutoCloseable {
    final List<AlarmTestLog> logs = new ArrayList<>();
    final List<EventPartition> parts = new ArrayList<>();
    final List<ManagedTimeHost> hosts = new ArrayList<>();

    void forward(AlarmChannel.Reserve request, EventPackages packages, BusinessKey group, Frame marker, int step) {
      var cause = new Calculation(group, null, AlarmBatch.trigger(marker), List.of());
      for (int i = 1; i < parts.size(); i++) {
        var previous = parts.get(i - 1);
        var target = parts.get(i);
        assertEquals(step, target.size());
        int offset = i == 1 ? Math.toIntExact(marker.takeoverSeq() - 1) : step;
        var batch = previous.confirmed(offset, request, target.part, marker);
        var outputs = new ArrayList<AlarmBatch.Output>();
        ManagedTimeHost.Snapshot state;
        if (i == 1) {
          for (var item : batch.items()) outputs.add(new AlarmBatch.Output(null, item.transfer().triggerId(),
              packages.evaluate(item.event(), marker.recordedAtMillis())));
          var branch = new ManagedTimeHost.BranchState(marker.takeoverSeq(), marker.closedThrough(), null,
              new TreeMap<>(), Map.of(), null);
          state = new ManagedTimeHost.Snapshot(target.part, Map.of(marker.branchId(), branch), 0, 0, 0, null);
        } else {
          var result = hosts.get(i - 2).confirmed(target.state, batch);
          state = result.state();
          for (var output : result.outputs()) {
            assertEquals(group, output.owner().key());
            assertEquals("out", output.port());
            var key = EventStateCodec.digest(List.of("alarm-event-v1", target.part, output.owner(),
                output.trigger(), output.port(), outputs.size()));
            var event = new EventRecord(id(key.value()), output.value(), Map.of());
            outputs.add(new AlarmBatch.Output(null, output.trigger(), event));
          }
        }
        append(i, batch.identity(), state, marker.recordedAtMillis(), cause, outputs);
        target = parts.get(i);
        assertEquals(Outcome.COMMITTED, logs.get(i).journal.lookup(target.reference(step + 1L)).outcome());
      }
    }

    void append(int i, byte[] input, ManagedTimeHost.Snapshot state, long clock,
                Calculation cause, List<AlarmBatch.Output> outputs) {
      parts.get(i).alarm(input, state, 0, clock, cause, outputs);
    }

    /** 只核对小时窗内已提交的原事件贡献。未到整点，不造封口、最终统计或零值。 */
    void counted(RuntimeArchive archive, int expected) {
      var count = parts.get(4);
      assertTrue(count.outputs().isEmpty());
      assertEquals(expected, parts.get(3).outputs().size());
      var committed = logs.get(4).journal.committed(count.reference(count.size()));
      var image = EventStateCodec.read(archive.read(committed.stateDigest()));
      var restored = image.restore(count.node, id("U01"));
      assertEquals(count.state, restored);
      assertEquals(committed.pendingActions(), image.actions());
      var state = restored.branches().get(id("hourly")).frames().get(id("count"));
      assertEquals(1, state.timers().size());
      assertEquals(2, state.states().size());
      var values = state.states().values();
      var period = (ObjectValue) values.stream().filter(ObjectValue.class::isInstance).findFirst().orElseThrow();
      assertEquals(Map.of("inputs", new Int64Value(expected), "duplicates", new Int64Value(0),
          "conflicts", new Int64Value(0)), period.values());
      var facts = (ListValue) values.stream().filter(ListValue.class::isInstance).findFirst().orElseThrow();
      assertEquals(expected, facts.values().size());
      var events = facts.values().stream().map(v -> (ObjectValue) v).toList();
      for (int i = 0; i < expected; i++) {
        var alarm = EventPartition.EVENTS.decode(parts.get(2).outputs().get(i));
        var fields = alarm.payload().values();
        var mapped = EventPartition.EVENTS.decode(parts.get(3).outputs().get(i)).payload().values();
        assertEquals(fields.get("eventId"), mapped.get("eventId"));
        var producer = ((TextValue) mapped.get("producerId")).value();
        var scope = ((TextValue) mapped.get("scopeId")).value();
        var key = new TextValue(producer.length() + ":" + producer + scope.length() + ":" + scope
            + ((TextValue) fields.get("eventId")).value());
        var entry = events.stream().filter(e -> key.equals(e.values().get("key"))).findFirst().orElseThrow();
        var evidence = (ObjectValue) entry.values().get("value");
        var fact = (ObjectValue) evidence.values().get("original");
        assertEquals(NullValue.INSTANCE, evidence.values().get("conflict"));
        assertEquals(fields.get("episodeId"), fact.values().get("episode"));
        assertEquals(fields.get("transition"), fact.values().get("action"));
        assertEquals(new Int64Value(alarm.eventTime().instant().toEpochMilli()), fact.values().get("time"));
      }
    }

    @Override public void close() {
      hosts.forEach(ManagedTimeHost::close);
      logs.forEach(AlarmTestLog::close);
    }
  }
}
