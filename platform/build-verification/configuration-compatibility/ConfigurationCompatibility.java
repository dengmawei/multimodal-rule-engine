import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.*;
import org.springframework.core.io.ByteArrayResource;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 只读两版 Git 对象。测试 Nacos 配置合并与选定功能的部署前置，不装配服务或导入系统环境。 */
public class ConfigurationCompatibility {
  static final String M2 = "b47cce482b49eadcbe24c424d58d5258161fde8d";
  static final String ORIGINAL = "fb75ae56a866cb5208d4696a1f01359fd447d3f7";
  static final Set<String> POWER_REVISIONS = Set.of(
      "099523ee901b5efe80bc9d5b332e1cbd87d78f29",
      "f1044efad04e52d022714a4392234d278ece6e1e");
  static final String NACOS = "config-examples/nacos/";
  static final String RUN = "gewu.managed-runs.";
  static final String START = "gewu.run-start.";
  static final String WORKER = "gewu.worker-runtime.";
  static final String TRIAL = "gewu.isolated-trial.";
  static final String GRAPH = "gewu.graph-workbench.";
  static final Map<String, List<String>> POWER_KEYS = Map.of(
      "control-service", List.of(RUN + "power-channels"),
      "workbench-service", List.of(GRAPH + "power-source-grants", GRAPH + "power-publications"));
  static final String WARNING = "gewu.assets.metering-expiry-warning";
  static final String CAPABILITIES = "gewu.worker-preparation.point-capabilities";
  static final JsonMapper JSON = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

  static final class Rejection extends RuntimeException {
    Rejection(String code) { super(code); }
  }

  static void check(boolean condition, String code) {
    if (!condition) throw new Rejection(code);
  }

  // 只输出固定检查名，解析器异常可能带原文，不向控制台转发。
  static String stage = "inputs";
  static int negatives;
  static void rejects(String code, Runnable action) {
    try {
      action.run();
    } catch (Rejection expected) {
      check(code.equals(expected.getMessage()), "wrong rejection: " + code);
      negatives++;
      return;
    }
    throw new Rejection("not rejected: " + code);
  }

  static byte[] show(String revision, String path) throws Exception {
    var git = new ProcessBuilder("git", "show", revision + ":platform/" + path)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    byte[] raw = git.getInputStream().readAllBytes();
    check(git.waitFor() == 0, "missing Git input: " + path);
    return raw;
  }

  static Map<String, String> load(String revision, String path) throws Exception {
    byte[] raw = show(revision, path);
    var entries = new TreeMap<String, String>();
    if (path.endsWith(".yaml")) {
      var yaml = new YamlPropertiesFactoryBean();
      yaml.setResources(new ByteArrayResource(raw));
      yaml.afterPropertiesSet();
      yaml.getObject().forEach((k, v) -> entries.put(k.toString(), v.toString()));
    } else {
      var properties = new Properties() {
        @Override public synchronized Object put(Object key, Object value) {
          check(!containsKey(key), "duplicate property: " + path);
          return super.put(key, value);
        }
      };
      properties.load(new InputStreamReader(new ByteArrayInputStream(raw), UTF_8));
      properties.forEach((k, v) -> entries.put(k.toString(), v.toString()));
    }
    return Map.copyOf(entries);
  }

  record Inputs(Map<String, String> app, Map<String, String> yaml, Map<String, String> example) {
    static Inputs read(String revision, String service) throws Exception {
      return new Inputs(load(revision, service + "/src/main/resources/application.properties"),
          load(revision, NACOS + service + ".yaml"), load(revision, NACOS + service + ".properties.example"));
    }
  }

  // 旧 Data ID 仍由新制品的 application.properties 兜底。普通外置子文件不参与 Spring 占位符解析。
  static Map<String, String> resolve(Map<String, String> app, Map<String, String> common,
                                     Map<String, String> service, Map<String, String> host) {
    var sources = new MutablePropertySources();
    var merged = new TreeMap<>(app);
    merged.putAll(common);
    merged.putAll(service);
    sources.addLast(new MapPropertySource("synthetic", new HashMap<>(host)));
    sources.addLast(new MapPropertySource("deployment", new HashMap<>(merged)));
    var resolver = new PropertySourcesPropertyResolver(sources);
    merged.replaceAll((key, raw) -> resolver.getRequiredProperty(key));
    return merged;
  }

  static Map<String, String> delta(Map<String, String> old, Map<String, String> current) {
    check(current.entrySet().containsAll(old.entrySet()), "old key removed or changed");
    var added = new TreeMap<>(current);
    added.keySet().removeAll(old.keySet());
    return added;
  }

  static Map<String, String> defaults(String service) {
    var added = new TreeMap<String, String>();
    switch (service) {
      case "control-service" -> {
        added.put(RUN + "enabled", "false");
        added.put(RUN + "sampling-enabled", "false");
        for (String key : List.of("grants", "sampling-channels", "alarm-markers", "event-cutoffs", "meter-progress"))
          added.put(RUN + key, "[]");
        added.put(START + "sampling-runtime-profile", "");
        added.put(WARNING, "P7D");
      }
      case "workbench-service" -> {
        for (String key : List.of("scenario-time-grants", "sampling-publications", "window-source-grants",
            "window-publications", "alarm-source-grants", "alarm-publications", "meter-source-grants",
            "meter-publications")) added.put(GRAPH + key, "[]");
        added.put(TRIAL + "enabled", "false");
        added.put(TRIAL + "directory", "");
      }
      case "worker-service" -> {
        for (String key : List.of("enabled", "channel-enabled")) added.put(WORKER + key, "false");
        for (String key : List.of("slots", "state-bytes", "timers", "recovery-bytes")) added.put(WORKER + key, "0");
        for (String key : List.of("control-service-id", "bootstrap-servers", "http-targets")) added.put(WORKER + key, "");
      }
      case "package-service" -> { }
      default -> throw new Rejection("unknown service");
    }
    return added;
  }

  // 这些是旧 YAML 已开启路径所需的主机输入。只检验来自合成变量的绑定，绝不读取路径内容。
  static List<String> hostKeys(String service) {
    return switch (service) {
      case "package-service" -> List.of("t02.connections-file", "t02.identity-file", "t02.temp-directory",
          "t05.runtime-file", "t06.runtime-file", "package-planning.runtime-file");
      case "workbench-service" -> List.of("t02.proxy-file", "t06.workbench-file", "graph-saves.runtime-file",
          "graph-workbench.profile-file", "run-preparation.control-token");
      case "control-service" -> List.of("run-start.runtime-file");
      case "worker-service" -> List.of("worker-preparation.runtime-file");
      default -> throw new Rejection("unknown service");
    };
  }

  static Map<String, String> hostBindings(String service, Inputs old) {
    var host = new TreeMap<String, String>();
    for (String suffix : hostKeys(service)) {
      String placeholder = old.app.get("gewu." + suffix);
      check(placeholder != null && placeholder.matches("\\$\\{[A-Z0-9_]+:\\}"), "host binding");
      host.put(placeholder.substring(2, placeholder.length() - 2), "synthetic-" + suffix);
    }
    return host;
  }

  static void requiredHost(String service, Map<String, String> values) {
    for (String suffix : hostKeys(service))
      check(("synthetic-" + suffix).equals(values.get("gewu." + suffix)), "host: " + suffix);
  }

  static Map<String, String> change(Map<String, String> source, String key, String value) {
    var copy = new TreeMap<>(source);
    copy.put(key, value);
    return copy;
  }

  static void bootstrap(String revision) throws Exception {
    var bootstrap = load(revision, "config-examples/nacos-bootstrap.yaml");
    check(bootstrap.equals(load(M2, "config-examples/nacos-bootstrap.yaml")), "bootstrap drift");
    check("yaml".equals(bootstrap.get("spring.cloud.nacos.config.file-extension")), "format");
    var host = new HashMap<String, String>();
    for (String key : List.of("SERVER_ADDR", "NAMESPACE", "GROUP", "USERNAME", "PASSWORD"))
      host.put("NACOS_" + key, "synthetic");
    host.put("spring.application.name", "control-service");
    var config = resolve(bootstrap, Map.of(), Map.of(), host);
    check("nacos:gewu-common?group=synthetic&refreshEnabled=false".equals(config.get("spring.config.import[0]"))
        && "nacos:control-service?group=synthetic&refreshEnabled=false".equals(config.get("spring.config.import[1]")),
        "shared and service Data ID order");
    for (String key : host.keySet()) {
      var missing = new HashMap<>(host);
      missing.remove(key);
      rejects("missing bootstrap", () -> {
        try {
          resolve(bootstrap, Map.of(), Map.of(), missing);
        } catch (org.springframework.util.PlaceholderResolutionException expected) {
          throw new Rejection("missing bootstrap");
        }
      });
    }
  }

  static void safe(Map<String, String> expected, Map<String, String> deployed) {
    check(deployed.entrySet().containsAll(expected.entrySet()), "unsafe defaults");
  }

  // 固定提交独立指定预期，不能靠被检查的样例推断新键是否必填。旧命令随 HEAD 的消费方切换。
  static boolean requiresPower(String revision) throws Exception {
    if (POWER_REVISIONS.contains(revision)) return true;
    if (ORIGINAL.equals(revision)) return false;
    check("HEAD".equals(revision), "unsupported revision");
    String config = "control-service/src/main/java/io/gewu/platform/control/config/ManagedRunConfiguration.java";
    return new String(show(revision, config), UTF_8).contains(RUN + "power-channels");
  }

  static void powerPair(String key, Map<String, String> app, Map<String, String> example) {
    check(app.containsKey(key), "missing application key");
    check(example.containsKey(key), "missing example key");
    check(app.get(key).equals(example.get(key)), "power example mismatch");
    check("[]".equals(app.get(key)), "nonempty power default");
  }

  static void powerRollback(String key, Inputs current, Map<String, String> common,
                            Map<String, String> prior, Map<String, String> host,
                            Map<String, String> expected) {
    powerPair(key, current.app, current.example);
    var app = new TreeMap<>(current.app);
    var example = new TreeMap<>(current.example);
    app.remove(key);
    example.remove(key);
    rejects("missing application key", () -> powerPair(key, app, current.example));
    rejects("missing example key", () -> powerPair(key, current.app, example));

    // 即便两侧同步误填也必须拒绝。哨兵仅证明覆盖仍在，不代表有效业务授权。
    String sentinel = "[{\"synthetic\":true}]";
    example.put(key, sentinel);
    rejects("power example mismatch", () -> powerPair(key, current.app, example));
    app.put(key, sentinel);
    rejects("nonempty power default", () -> powerPair(key, app, example));

    // 单独残留任一项时，恢复旧键不能撤销该项。还原整个旧 Data ID 后再核对高优先级覆盖。
    var overlay = change(current.yaml, key, sentinel);
    overlay.putAll(prior);
    rejects("unsafe defaults", () -> safe(expected, resolve(current.app, common, overlay, host)));
    rejects("unsafe defaults", () -> safe(expected, resolve(current.app, common, prior, change(host, key, sentinel))));
    safe(expected, resolve(current.app, common, prior, host));

    // 合成的 Spring 占位符只放在演练 Data ID，分别验证缺省分支和主机值残留。
    var placeholder = change(prior, key, "${SYNTHETIC_POWER:[]}");
    safe(expected, resolve(current.app, common, placeholder, host));
    var stale = change(host, "SYNTHETIC_POWER", sentinel);
    rejects("unsafe defaults", () -> safe(expected, resolve(current.app, common, placeholder, stale)));
  }

  static void verify(String revision, boolean power, String service, Map<String, String> common) throws Exception {
    stage = service;
    var old = Inputs.read(M2, service);
    var current = Inputs.read(revision, service);
    var additions = defaults(service);
    var powerKeys = power ? POWER_KEYS.getOrDefault(service, List.of()) : List.<String>of();
    for (String key : powerKeys) additions.put(key, "[]");
    var examples = new TreeMap<>(additions);
    examples.keySet().removeIf(key -> key.startsWith(TRIAL));
    var yaml = service.equals("workbench-service")
        ? Map.of(TRIAL + "enabled", "false", GRAPH + "scenario-time-grants", "[]") : Map.of();
    check(delta(old.example, current.example).equals(examples), "example changes");
    check(delta(old.yaml, current.yaml).equals(yaml), "YAML changes");
    check(delta(old.app, current.app).keySet().equals(additions.keySet()), "application changes");
    safe(additions, resolve(current.app, Map.of(), Map.of(), Map.of()));

    var host = hostBindings(service, old);
    var baseline = resolve(old.app, common, old.yaml, host);
    var upgraded = resolve(current.app, common, old.yaml, host);
    var deployed = resolve(current.app, common, current.yaml, host);
    check(delta(baseline, upgraded).equals(additions) && deployed.equals(upgraded), "old deployment drift");
    // 复用原 Data ID 的非默认端口，仅补充新字段，不能用新版模板覆盖旧部署的选择。
    var prior = change(old.yaml, "server.port", "19001");
    for (String key : powerKeys) powerRollback(key, current, common, prior, host, additions);
    var patched = new TreeMap<>(prior);
    patched.putAll(delta(old.yaml, current.yaml));
    var expanded = resolve(current.app, common, patched, host);
    check(delta(resolve(old.app, common, prior, host), expanded).equals(additions)
        && "19001".equals(expanded.get("server.port")), "custom deployment drift");
    requiredHost(service, deployed);
    for (String name : host.keySet()) {
      var missing = new HashMap<>(host);
      var suffix = missing.remove(name).substring("synthetic-".length());
      rejects("host: " + suffix, () -> requiredHost(service, resolve(current.app, common, old.yaml, missing)));
    }

    var feature = switch (service) {
      case "control-service" -> control(deployed);
      case "worker-service" -> worker(deployed);
      case "workbench-service" -> workbench(deployed);
      default -> Map.<String, String>of();
    };
    // 演练用整份旧 Data ID 替换。增量覆盖会残留新许可，即使旧版制品不识别也不得视为已撤回。
    if (!feature.isEmpty()) {
      var enabled = new TreeMap<>(patched);
      enabled.putAll(feature);
      var active = resolve(current.app, common, enabled, host);
      check(active.entrySet().containsAll(feature.entrySet()), "feature override");
      enabled.putAll(prior);
      rejects("unsafe defaults", () -> safe(additions, resolve(current.app, common, enabled, host)));
    }
    var reverted = resolve(current.app, common, prior, host);
    safe(additions, reverted);
    check(reverted.equals(expanded) && resolve(old.app, common, prior, host).equals(
        change(baseline, "server.port", "19001")), "rollback");
    if (service.equals("workbench-service")) {
      // 旧 YAML 未显式关闭新开关，回退时还需撤销主机上残留的启用变量及目录。
      var stale = change(host, "WORKBENCH_ISOLATED_TRIAL_ENABLED", "true");
      rejects("unsafe defaults", () -> safe(additions, resolve(current.app, common, prior, stale)));
      safe(additions, resolve(current.app, common, patched, stale));
      var privatePath = change(host, "WORKBENCH_ISOLATED_TRIAL_DIRECTORY", "synthetic");
      rejects("unsafe defaults", () -> safe(additions, resolve(current.app, common, prior, privatePath)));
    }
    if (service.equals("control-service")) {
      var catalog = change(prior, "gewu.acquisition.enabled", "true");
      catalog.put("gewu.kafka-source.space-id", "space");
      var values = resolve(current.app, common, catalog,
          change(host, "CONTROL_ACQUISITION_DATABASE_FILE", "synthetic"));
      assets(values);
    }
    System.out.printf("PASS %s old=%d appAdded=%d yamlAdded=%d exampleAdded=%d hostMissing=%d%n",
        service, baseline.size(), additions.size(), yaml.size(), examples.size(), host.size());
  }

  static void enabled(Map<String, String> values, String key) {
    check("true".equals(values.get(key)), key);
  }

  static void nonblank(Map<String, String> values, String key) {
    check(!values.getOrDefault(key, "").isBlank(), key);
  }

  static void budget(Map<String, String> values) {
    enabled(values, "gewu.worker-preparation.enabled");
    enabled(values, WORKER + "enabled");
    nonblank(values, CAPABILITIES);
    for (String suffix : List.of("slots", "state-bytes", "timers", "recovery-bytes")) {
      String key = WORKER + suffix;
      try {
        long limit = suffix.equals("slots") ? Integer.parseInt(values.get(key)) : Long.parseLong(values.get(key));
        check(limit >= (suffix.equals("timers") ? 0 : 1), key);
      } catch (NumberFormatException invalid) {
        throw new Rejection(key);
      }
    }
    if ("true".equals(values.get(WORKER + "channel-enabled"))) {
      nonblank(values, WORKER + "bootstrap-servers");
      nonblank(values, WORKER + "http-targets");
    }
  }

  static Map<String, String> worker(Map<String, String> values) {
    var active = change(values, WORKER + "enabled", "true");
    active.put(CAPABILITIES, "KEYED_STATE_V1");
    active.put(WORKER + "control-service-id", "control-service");
    active.put(WORKER + "slots", "1");
    active.put(WORKER + "state-bytes", "4096");
    active.put(WORKER + "recovery-bytes", "4096");
    budget(active); // 无定时器的样本允许零，状态与恢复容量必须为正。
    for (String key : List.of("slots", "state-bytes", "recovery-bytes"))
      rejects(WORKER + key, () -> budget(change(active, WORKER + key, "0")));
    rejects(WORKER + "slots", () -> budget(change(active, WORKER + "slots", "2147483648")));
    rejects(WORKER + "timers", () -> budget(change(active, WORKER + "timers", "-1")));
    rejects(CAPABILITIES, () -> budget(change(active, CAPABILITIES, "")));
    active.put(WORKER + "channel-enabled", "true");
    rejects(WORKER + "enabled", () -> budget(change(active, WORKER + "enabled", "false")));
    rejects(WORKER + "bootstrap-servers", () -> budget(active));
    active.put(WORKER + "bootstrap-servers", "synthetic.invalid:9092");
    rejects(WORKER + "http-targets", () -> budget(active));
    active.put(WORKER + "http-targets", "[]");
    budget(active);
    return Map.of(WORKER + "enabled", "true");
  }

  static void trial(Map<String, String> values) {
    enabled(values, TRIAL + "enabled");
    enabled(values, "gewu.graph-saves.enabled");
    enabled(values, "gewu.run-preparation.enabled");
    check(Path.of(values.get(TRIAL + "directory")).isAbsolute(), "trial directory");
  }

  // 严格告警场景只接受当前空间、冻结绑定的唯一已核验进度。旧默认空数组不授予该能力。
  static void timeGrant(String text, String digest) {
    var grants = parse(text);
    check(grants.isArray(), "time grant format");
    int matches = 0;
    for (var grant : grants) {
      if ("space".equals(grant.path("spaceId").asString(""))
          && digest.equals(grant.path("bindingDigest").asString(""))) {
        check("VERIFIED_MARKER".equals(grant.path("progress").asString("")), "alarm progress");
        matches++;
      }
    }
    check(matches == 1, "time grant count");
  }

  static Map<String, String> workbench(Map<String, String> values) {
    var active = change(values, TRIAL + "enabled", "true");
    rejects("trial directory", () -> trial(active));
    rejects("trial directory", () -> trial(change(active, TRIAL + "directory", "relative")));
    active.put(TRIAL + "directory", Path.of("synthetic").toAbsolutePath().toString());
    trial(active);
    for (String key : List.of("gewu.graph-saves.enabled", "gewu.run-preparation.enabled"))
      rejects(key, () -> trial(change(active, key, "false")));
    String digest = "sha256:" + "1".repeat(64);
    String grant = """
        {"spaceId":"space","bindingDigest":"%s","progress":"VERIFIED_MARKER",
         "reliableCutoff":true,"capabilities":["KEYED_STATE_V1"]}
        """.formatted(digest);
    String single = "[" + grant + "]";
    timeGrant(single, digest);
    rejects("time grant count", () -> timeGrant(values.get(GRAPH + "scenario-time-grants"), digest));
    rejects("time grant count", () -> timeGrant(single, "sha256:" + "2".repeat(64)));
    rejects("time grant count", () -> timeGrant("[" + grant + "," + grant + "]", digest));
    rejects("alarm progress", () -> timeGrant(single.replace("VERIFIED_MARKER", "BOUNDED_DISORDER"), digest));
    return Map.of(TRIAL + "enabled", "true");
  }

  static tools.jackson.databind.JsonNode parse(String raw) {
    try {
      return JSON.readTree(raw);
    } catch (tools.jackson.core.JacksonException invalid) {
      throw new Rejection("invalid JSON");
    }
  }

  // 固定一次合成 START 请求，只检验该主体的单项许可，不能据此推断已获生产写权或执行准备。
  static final String POLICY = """
      [{"tenantId":"test","orgId":"org","spaceId":"space","serviceActor":"control","actorId":"reader",
        "ruleId":"rule","runId":"run","expiresAtMillis":2000,"operations":["START"]}]
      """;
  static void start(Map<String, String> values) {
    enabled(values, START + "enabled");
    enabled(values, RUN + "enabled");
    var grants = parse(values.get(RUN + "grants"));
    check(grants.isArray() && !grants.isEmpty(), "grant count");
    var wanted = parse(POLICY).get(0);
    int matches = 0;
    for (var grant : grants) {
      if (!wanted.get("spaceId").equals(grant.get("spaceId"))
          || !wanted.get("ruleId").equals(grant.get("ruleId"))
          || !wanted.get("runId").equals(grant.get("runId"))) continue;
      if (!grant.path("expiresAtMillis").isIntegralNumber()
          || grant.path("expiresAtMillis").longValue() <= 1000) continue;
      for (String key : List.of("tenantId", "orgId", "serviceActor"))
        check(wanted.get(key).equals(grant.get(key)), "grant authority");
      if (!wanted.get("actorId").equals(grant.get("actorId"))) continue;
      var operations = grant.path("operations");
      check(operations.isArray() && operations.valueStream().anyMatch(op -> "START".equals(op.asString(""))),
          "grant operation");
      matches++;
    }
    check(matches == 1, "grant scope");
  }

  static void sampling(Map<String, String> values) {
    start(values);
    enabled(values, RUN + "sampling-enabled");
    enabled(values, START + "worker-enabled");
    enabled(values, START + "point-lifecycle-enabled");
    check("worker".equals(values.get(START + "point-execution-owner")), "execution owner");
    nonblank(values, START + "point-worker-grant");
    nonblank(values, START + "sampling-runtime-profile");
    var profile = parse(values.get(START + "sampling-runtime-profile"));
    var count = profile.path("capacity").path("partitions");
    check(count.isInt() && count.intValue() >= 1 && count.intValue() <= 128
        && count.toString().equals(values.get(START + "sampling-partitions")), "partition mismatch");
  }

  static void assets(Map<String, String> values) {
    enabled(values, "gewu.assets.enabled");
    nonblank(values, "gewu.assets.space-id");
    nonblank(values, "gewu.acquisition.database-file");
    if ("true".equals(values.get("gewu.acquisition.enabled")))
      check(values.get("gewu.assets.space-id").equals(values.get("gewu.kafka-source.space-id")), "asset scope");
    try {
      var warning = Duration.parse(values.get(WARNING));
      check(!warning.isNegative(), WARNING);
      warning.toMillis();
    } catch (java.time.DateTimeException | ArithmeticException invalid) {
      throw new Rejection(WARNING);
    }
  }

  static Map<String, String> control(Map<String, String> values) {
    var active = change(values, RUN + "enabled", "true");
    String key = RUN + "grants";
    rejects("grant count", () -> start(active));
    active.put(key, POLICY);
    start(active);
    rejects(START + "enabled", () -> start(change(active, START + "enabled", "false")));
    rejects("invalid JSON", () -> start(change(active, key, POLICY + "[]")));
    rejects("grant scope", () -> start(change(active, key, POLICY.replace("\"space\"", "\"other\""))));
    rejects("grant scope", () -> start(change(active, key, POLICY.replace("2000", "1000"))));
    var duplicate = POLICY.strip().substring(1, POLICY.strip().length() - 1);
    rejects("grant scope", () -> start(change(active, key, "[" + duplicate + "," + duplicate + "]")));
    rejects("grant authority", () -> start(change(active, key,
        "[" + duplicate + "," + duplicate.replace("\"test\"", "\"other\"") + "]")));
    rejects("grant operation", () -> start(change(active, key, POLICY.replace("START", "REVOKE"))));
    active.put(RUN + "sampling-enabled", "true");
    active.put(START + "point-lifecycle-enabled", "true");
    active.put(START + "point-worker-grant", "space/worker/sha256:" + "a".repeat(64));
    rejects(START + "sampling-runtime-profile", () -> sampling(active));
    active.put(START + "sampling-runtime-profile", """
        {"capacity":{"partitions":1,"computeConcurrency":1,"commitConcurrency":1,"partitionBytes":4096,
        "partitionTimers":0,"memberBytes":256,"memberTimers":0},"resourceClasses":["default"],
        "formats":[{"kind":"MAP","codec":"public-value-json","version":"1"}],"atomicRecovery":true}
        """);
    sampling(active);
    rejects("partition mismatch", () -> sampling(change(active, START + "sampling-partitions", "2")));
    rejects(RUN + "enabled", () -> sampling(change(active, RUN + "enabled", "false")));
    rejects("execution owner", () -> sampling(change(active, START + "point-execution-owner", "control")));

    var asset = change(values, "gewu.assets.enabled", "true");
    rejects("gewu.assets.space-id", () -> assets(asset));
    asset.put("gewu.assets.space-id", "space");
    rejects("gewu.acquisition.database-file", () -> assets(asset));
    asset.put("gewu.acquisition.database-file", "synthetic");
    assets(asset);
    rejects("asset scope", () -> assets(change(asset, "gewu.acquisition.enabled", "true")));
    for (String invalid : List.of("-PT1S", "seven", "P999999999999D"))
      rejects(WARNING, () -> assets(change(asset, WARNING, invalid)));
    return Map.of(key, POLICY, RUN + "enabled", "true");
  }

  public static void main(String[] args) {
    try {
      var revision = args.length == 0 ? "HEAD" : args[0];
      boolean power = requiresPower(revision);
      bootstrap(revision);
      var common = load(revision, NACOS + "gewu-common.yaml");
      check(common.equals(load(M2, NACOS + "gewu-common.yaml"))
          && common.equals(load(M2, NACOS + "gewu-common.properties.example"))
          && common.equals(load(revision, NACOS + "gewu-common.properties.example"))
          && common.equals(Map.of("spring.cloud.loadbalancer.retry.enabled", "false",
              "spring.cloud.loadbalancer.cache.enabled", "false")), "shared defaults");
      for (String service : List.of("package-service", "workbench-service", "control-service", "worker-service"))
        verify(revision, power, service, common);
      check(negatives == (power ? 80 : 59), "incomplete rejection matrix");
      if (power) System.out.printf("PASS revision=%s powerKeys=3 powerRejections=21%n", revision);
      System.out.printf("PASS bootstrap, shared defaults, replacement rollback, expected rejections=%d%n", negatives);
    } catch (Rejection failure) {
      System.out.println("FAIL " + stage + ": " + failure.getMessage());
      System.exit(1);
    } catch (Exception failure) {
      System.out.println("FAIL " + stage + ": " + failure.getClass().getSimpleName());
      System.exit(1);
    }
  }
}
