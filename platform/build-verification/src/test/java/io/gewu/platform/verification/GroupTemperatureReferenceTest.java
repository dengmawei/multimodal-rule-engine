package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.verification.GroupTemperatureReference.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

class GroupTemperatureReferenceTest {
  private static final JsonMapper JSON = JsonMapper.builder()
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
      .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
      .build();
  private static final Map<Integer, Sample> samples = new LinkedHashMap<>();
  private static Assets assets;
  private static List<Branch> branches;
  private static List<String> expected;

  private static String resource(String file) throws IOException {
    try (var stream = GroupTemperatureReferenceTest.class.getResourceAsStream(
        "/group-temperature/v1/" + file)) {
      return new String(Objects.requireNonNull(stream, file).readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @BeforeAll
  static void load() throws IOException {
    assets = JSON.readValue(resource("assets.json"), Assets.class);
    var scenarios = JSON.readValue(resource("scenarios.json"), Scenarios.class);
    branches = scenarios.branches();
    expected = resource("expected.csv").lines().toList();

    var lines = resource("readings.jsonl").lines().toList();
    assertEquals(scenarios.positionByLine().size(), lines.size());
    for (int i = 0; i < lines.size(); i++) {
      int position = scenarios.positionByLine().get(i);
      var sample = JSON.readValue(lines.get(i), Sample.class);
      assertNull(samples.put(position, sample), "位置重复 " + position);
    }
  }

  @Test
  void fixedInputsAndBindings() {
    assertEquals(new Assets("G1", Map.of(
        "P101", new Binding("D1", "properties.de"),
        "P102", new Binding("D2", "properties.de"))), assets);
    assertEquals(List.of("normal", "replay", "beforeExpiry", "expiryRefill",
        "lostSecond", "lostThird", "addB"), branches.stream().map(Branch::name).toList());

    long origin = samples.get(100).timestamp();
    assertSample(100, "D1", origin, 10, 41);
    assertSample(101, "D2", origin, 40, 42);
    assertSample(102, "D1", origin + 5000, 20, 43);
    assertSample(103, "D1", origin + 9000, 30, 44);
    assertSample(104, "D1", origin + 10000, 30, 45);
    assertSample(105, "D1", origin + 14999, 32, 46);
    assertSample(106, "D1", origin + 15000, 32, 47);
    assertSample(107, "D2", origin + 16000, 42, 48);
  }

  private static void assertSample(int position, String device, long time, int de, int nde) {
    assertEquals(new Sample(device, time, Map.of("de", de, "nde", nde)), samples.get(position));
  }

  private static List<String> recalculate(Assets snapshot) {
    var rows = branches.stream()
        .flatMap(branch -> GroupTemperatureReference.calculate(snapshot, samples, branch).stream())
        .map(Step::csv);
    String header = "branch,position,version,outcome,P101_C,P101_age_ms,P102_C,P102_age_ms,newEffects_C";
    return Stream.concat(Stream.of(header), rows).toList();
  }

  private static void verify(List<String> actual) {
    // 逐行比较，既不按温度去重，也不把同一目标的多次生效折叠成一次。
    assertIterableEquals(expected, actual, "逐步预期与复算结果不一致");
  }

  @Test
  void matchesEveryStep() throws IOException {
    var actual = recalculate(assets);
    // 比对前留存本次复算表，便于定位差异，绝不回写样本目录。
    var target = Files.createDirectories(Path.of("target"));
    Files.write(target.resolve("group-temperature-v1-actual.csv"), actual);
    verify(actual);
  }

  @Test
  void futureReadingCannotContribute() {
    var reversed = new Branch("outOfOrder", List.of(102, 101), null, null);
    var second = GroupTemperatureReference.calculate(assets, samples, reversed).get(1);
    assertTrue(second.effects().isEmpty());
  }

  @Test
  void rejectsNonDriveEnd() {
    var wrong = new Assets("G1", Map.of(
        "P101", new Binding("D1", "properties.nde"),
        "P102", new Binding("D2", "properties.nde")));
    var actual = recalculate(wrong);
    assertTrue(actual.get(2).endsWith(",A=41.5"));
    assertThrows(AssertionError.class, () -> verify(actual));
  }

  @Test
  void rejectsWrongMeanDuplicateEffectAndMissingEffect() {
    var actual = new ArrayList<>(recalculate(assets));
    verify(actual);
    // 仅篡改新增效果，读数、年龄、行数和事件顺序全部保持正确。
    corruptEffect(actual, "normal,102,", "A=25");
    corruptEffect(actual, "lostSecond,102,V3,RETRY,", "A=30");
    corruptEffect(actual, "replay,104,", "-");
    corruptEffect(actual, "addB,103,", "A=35");
  }

  private static void corruptEffect(List<String> actual, String prefix, String replacement) {
    String original = actual.stream().filter(row -> row.startsWith(prefix)).findFirst().orElseThrow();
    int index = actual.indexOf(original);
    actual.set(index, original.substring(0, original.lastIndexOf(',') + 1) + replacement);
    assertThrows(AssertionError.class, () -> verify(actual), prefix);
    actual.set(index, original);
  }
}
