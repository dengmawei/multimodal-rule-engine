package io.gewu.platform.worker.ingress;

import io.gewu.examples.eventcount.Samples;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeWindow.*;
import io.gewu.platform.json.*;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.configuration.PlanningConfigurationNormalizer.Defaults;
import io.gewu.platform.plan.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.*;
import io.gewu.platform.worker.host.ManagedTimeHost;
import io.gewu.platform.worker.host.ManagedTimeHost.*;
import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipFile;
import static io.gewu.examples.eventcount.Samples.*;
import static io.gewu.platform.worker.ingress.ManagedTimeSamples.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** 真实规划、入口、分支队列和宿主。以样本索引模拟上游已提交事件，内存日志不代表外部持久化。 */
public class EventCountProbe {
  private static final Set<String> CAPS = Set.of("PORT_DISCOVERY_V1", "KEYED_STATE_V1",
      "MANAGED_CALLBACKS_V2.EVENT.EVENT_TIME.WINDOW.MAP");
  private static final Duration LIMIT = Duration.ofSeconds(25);

  public static void main(String[] args) throws Exception {
    var root = Path.of("target/probes").toAbsolutePath();
    var zip = Path.of("target/packages/event-count-1.0.0.zip");
    var digest = new PackageDigest(Files.readString(Path.of(zip + ".digest")).strip());
    var space = PARTITION.spaceId();
    var trust = TrustedPluginPolicy.read(new ByteArrayInputStream((space.value() + " " + digest.value()).getBytes(UTF_8)));
    var profile = ValidationProfile.defaults();
    var planner = new PackageNodePlanner(profile, trust, PlanningProcess.currentExplodedOrPlainJars(), 10000);
    var validation = new ValidationContext(id("event-count"), root, () -> false);
    var context = new ResolveContext(NODE, new Revision("1"), Map.of(), CAPS);
    try (var material = new MaterialPreparer(profile).prepare(
        new PackageMaterial("event-count", () -> Files.newInputStream(zip), digest), validation);
         var archive = new ZipFile(zip.toFile())) {
      assertTrue(material.staticResult().staticChecksPassed(), material.staticResult().diagnostics().toString());
      var manifest = new ManifestJsonCodec().read(new String(
          archive.getInputStream(archive.getEntry("manifest.json")).readAllBytes(), UTF_8));
      var jar = Files.write(root.resolve("operator.jar"),
          archive.getInputStream(archive.getEntry(manifest.backend().entryJar().value())).readAllBytes());
      System.out.println(digest.value() + " STATIC_OK");
      var example = manifest.annotations().get("gewu:example");
      var twoHours = Samples.twoHours(example);
      var limited = example.replace("\"maxObjects\":8", "\"maxObjects\":1");
      assertNotEquals(example, limited);
      for (var config : List.of(example, twoHours, limited)) {
        try (var session = planner.prepare(space, material, context, config, Defaults.APPLY_DIRECT_LITERALS, validation)) {
          var discovered = session.discover(LIMIT);
          assertEquals("OK", discovered.code(), discovered.diagnostics().toString());
          var input = new InputContracts(Map.of("in", List.of(new InputContracts.Binding(
              id("edge"), id("upstream"), "out", Samples.input()))));
          var result = session.resolve(input, LIMIT);
          assertEquals("OK", result.code(), result.diagnostics().toString());
          assertEquals(digest, result.resolved().packageDigest());
          assertEquals(CAPS, result.resolved().requiredCapabilities());
          if (config.equals(limited)) {
            overflow(result.resolved(), jar, manifest.backend().factoryClass());
          } else {
            for (String origin : List.of("local", "external"))
              replay(result.resolved(), jar, manifest.backend().factoryClass(), origin, config.equals(example) ? 1 : 2);
          }
        }
      }
    }
  }

  private static ManagedTimeHost host(PluginClassLoader loader, String name, ResolvedNode node, Route route,
                                      List<InputEvent> samples) throws Exception {
    var factory = loader.loadClass(name);
    assertSame(loader, factory.getClassLoader());
    var binding = new Binding(node, (OperatorFactory) factory.getConstructor().newInstance(), Map.of(),
        Map.of("in", Samples.input()), frame -> {
          int index = ManagedTimeSamples.number(ManagedTimeSamples.decode(frame).get(0).event().value());
          return List.of(samples.get(index));
        }, action -> Phase.CLOSE_INTERVAL, d -> fail(d.message()));
    return new ManagedTimeHost(PARTITION, new Limits(1, 32, 500000, 2 * HOUR, 64, 100, 10),
        CAPS, List.of(binding), List.of(route));
  }

  private static Route route(int hours) {
    var branch = new IngressBranch(REF, id(hours == 1 ? "hourly" : "twoHours"), GROUP, Policy.STRICT,
        ProgressSource.VERIFIED_MARKER, 0, 120000, List.of(new IngressBranch.Input(
            new IngressBranch.Lane(0, A), List.of(POINT))));
    return new Route(branch, Mode.ORDERED, List.of(NODE), at -> {
      long width = HOUR * hours;
      long start = START + Math.floorDiv(at - START, width) * width;
      return new RuntimeWindow(2, branch.branchId(), start, start + width, branch.policy(), branch.progress(), null, null);
    });
  }

  private static void overflow(ResolvedNode node, Path jar, String factory) throws Exception {
    var route = route(1);
    var data = samples("local").subList(0, 6);
    var inputs = data.stream().map(Samples.Sample::input).toList();
    try (var source = new Source(route); var loader = new PluginClassLoader(new URL[]{jar.toUri().toURL()});
         var worker = host(loader, factory, node, route, inputs)) {
      var state = worker.empty();
      for (int i = 0; i < data.size(); i++) {
        var input = inputs.get(i).event();
        state = worker.apply(state, source.sample(A, data.get(i).at(), input.eventTime().instant().toEpochMilli(), i)).state();
      }
      var before = worker.apply(state, source.progress(START + 3598000)).state();
      assertEquals(1, before.items());
      var marker = source.progress(START + HOUR);
      for (int i = 0; i < 2; i++) {
        var error = assertThrows(IllegalStateException.class, () -> worker.apply(before, marker));
        assertEquals("EVENT_OBJECT_LIMIT", error.getMessage());
        assertEquals(START + 3598000, before.branches().get(route.branch().branchId()).closedThrough());
        assertEquals(1, before.items());
      }
      System.out.println("EVENT_OBJECT_LIMIT twice, E4 still pending, no final result");
    }
  }

  private static void replay(ResolvedNode node, Path jar, String factory, String origin, int hours) throws Exception {
    var route = route(hours);
    var data = samples(origin);
    var inputs = data.stream().map(Samples.Sample::input).filter(Objects::nonNull).toList();
    var urls = new URL[]{jar.toUri().toURL()};
    try (var source = new Source(route)) {
      Snapshot state;
      try (var loader = new PluginClassLoader(urls); var worker = host(loader, factory, node, route, inputs)) {
        state = worker.empty();
        for (int i = 0; i < 2; i++) {
          var result = worker.apply(state, source.sample(A, data.get(i).at(),
              inputs.get(i).event().eventTime().instant().toEpochMilli(), i));
          assertEquals(Decision.BUFFERED, result.decision());
          state = result.state();
        }
        var flushed = worker.apply(state, source.progress(START + 300000));
        assertEquals(1, flushed.state().items());
        assertTrue(flushed.outputs().isEmpty());
        state = flushed.state();
      }

      // 同刻 E1 留在缓冲区，恢复后接入换位置的重发；进度到窗尾才结算。
      try (var loader = new PluginClassLoader(urls); var worker = host(loader, factory, node, route, inputs)) {
        int index = 2;
        for (var sample : data.subList(2, data.size())) {
          if (sample.input() != null) {
            var input = sample.input().event();
            var applied = worker.apply(state, source.sample(A, sample.at(), input.eventTime().instant().toEpochMilli(), index++));
            assertEquals(Decision.BUFFERED, applied.decision());
            assertTrue(applied.outputs().isEmpty());
            state = applied.state();
            continue;
          }
          var progress = source.progress(sample.at());
          var applied = worker.apply(state, progress);
          assertEquals(applied, worker.apply(state, progress));
          state = applied.state();
          int end = Math.toIntExact((sample.at() - START) / 1000);
          assertEquals(0, state.items());
          if (end == 3600 && hours == 2) {
            assertTrue(applied.outputs().isEmpty());
          } else {
            assertEquals(1, applied.outputs().size());
            var row = applied.outputs().get(0).value();
            compare(row, end - hours * 3600, end);
            System.out.println(origin + " " + hours + "h " + row.payload().values());
          }
        }
        var late = worker.apply(state, source.sample(A, START + 2 * HOUR + 1, START + 3598000, 5));
        assertEquals(Decision.LATE, late.decision());
        assertTrue(late.outputs().isEmpty());
        var clean = worker.apply(late.state(), source.progress(START + 3 * HOUR));
        assertTrue(clean.outputs().isEmpty());
        assertEquals(0, clean.state().timers());
        assertTrue(clean.state().branches().get(route.branch().branchId()).frames().get(NODE).states().isEmpty());
        System.out.println(origin + " " + hours + "h REOPEN_REPLAY_LATE_CLEAN_OK");
      }
    }
  }
}
