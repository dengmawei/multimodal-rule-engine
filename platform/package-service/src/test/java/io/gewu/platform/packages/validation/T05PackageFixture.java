package io.gewu.platform.packages.validation;

import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.json.ManifestJsonCodec;
import java.io.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipInputStream;

/** Actual SDK entry classes packaged by the established T04 fixture. Test scope only. */
public final class T05PackageFixture {
  private T05PackageFixture() {}

  public static byte[] valid() throws Exception {
    return new ControlledEntryValidationTest().fixture();
  }

  public static byte[] valid(String version) throws Exception {
    var entries = new LinkedHashMap<String, byte[]>();
    try (var input = new ZipInputStream(new ByteArrayInputStream(valid()))) {
      for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry())
        if (!entry.isDirectory()) entries.put(entry.getName(), input.readAllBytes());
    }
    entries.put(
        "manifest.json", PackageFixtures.text(new ManifestJsonCodec().write(manifest(version))));
    return PackageFixtures.zip(entries);
  }

  public static Manifest manifest(String version) {
    return new ManifestJsonCodec()
        .read(
            PackageFixtures.MANIFEST
                .replace("\"packageVersion\":\"0.1.0\"", "\"packageVersion\":\"" + version + "\"")
                .replace("example.Planner", "testplugin.TrustedPlanner")
                .replace("example.Factory", "testplugin.TrustedFactory"));
  }

  public static byte[] slow(String version) throws Exception {
    var entries = new LinkedHashMap<String, byte[]>();
    try (var input = new ZipInputStream(new ByteArrayInputStream(valid(version)))) {
      for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry())
        if (!entry.isDirectory()) entries.put(entry.getName(), input.readAllBytes());
    }
    var manifest =
        new ManifestJsonCodec()
            .read(
                new String(entries.get("manifest.json"), java.nio.charset.StandardCharsets.UTF_8));
    String jarPath = manifest.backend().entryJar().value();
    var bytes = new ByteArrayOutputStream();
    try (var out = new java.util.zip.ZipOutputStream(bytes);
        var in = new ZipInputStream(new ByteArrayInputStream(entries.get(jarPath)))) {
      for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
        out.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
        in.transferTo(out);
        out.closeEntry();
      }
      out.putNextEntry(new java.util.zip.ZipEntry("testplugin/SlowPlanner.class"));
      try (var data =
          T05PackageFixture.class.getResourceAsStream("/testplugin/SlowPlanner.class")) {
        data.transferTo(out);
      }
      out.closeEntry();
    }
    entries.put(jarPath, bytes.toByteArray());
    entries.put(
        "manifest.json",
        PackageFixtures.text(
            new ManifestJsonCodec()
                .write(manifest)
                .replace("testplugin.TrustedPlanner", "testplugin.SlowPlanner")));
    return PackageFixtures.zip(entries);
  }

  public static Manifest manifest() {
    return new ManifestJsonCodec()
        .read(
            PackageFixtures.MANIFEST
                .replace("example.Planner", "testplugin.TrustedPlanner")
                .replace("example.Factory", "testplugin.TrustedFactory"));
  }

  public static byte[] planning(String version) throws Exception {
    return planning(version, "{\"operatorType\":\"example.test.counter\"}");
  }

  static byte[] planning(String version, String definition) throws Exception {
    var contents = PackageFixtures.valid();
    contents.put("definition.json", PackageFixtures.text(definition));
    contents.put("manifest.json", PackageFixtures.text(PackageFixtures.MANIFEST
        .replace("\"0.1.0\"", "\"" + version + "\"")
        .replace("example.Planner", "testplugin.PreparedPlanningEntry")
        .replace("example.Factory", "testplugin.TrustedFactory")
        .replace("\"providedCapabilities\":[]", "\"providedCapabilities\":[\"PORT_DISCOVERY_V1\"]")));
    contents.put("schemas/config.schema.json", PackageFixtures.text("""
        {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","required":["port"],
         "properties":{"port":{"type":"string","default":"temperature-out"}},"additionalProperties":false}
        """));
    return planningJar(contents, testplugin.PreparedPlanningEntry.class);
  }

  static final String FIXED_DEFINITION = """
      {"operatorType":"example.test.counter","displayName":"Fixed temperature","inputPorts":[],
       "outputPorts":[{"portId":"temperature-out","direction":"OUTPUT","role":"measurement",
         "connections":{"min":1,"max":1},"requirement":{"acceptedKinds":["measurement"],
           "acceptedChanges":["APPEND"],"timeDomain":"EVENT_TIME","fields":[],"acceptedQuality":["ORIGINAL_VALID"],
           "completeChangesRequired":true,"acceptsDeletes":false},"outputRule":"FIXED"}],
       "fixedOutputContracts":{"temperature-out":{"contractId":"fixed-temperature","recordKinds":["measurement"],
         "fields":{},"keySemantics":{"kind":"device","fields":["entityKey"],"encoding":"key"},
         "timeSemantics":{"domain":"EVENT_TIME","field":"eventTime","quantumNanos":"1","businessTimeFields":{}},
         "changeSemantics":{"modes":["APPEND"],"resultKeyFields":[],"completeChanges":true,"deletesAllowed":false},
         "qualityCodes":["ORIGINAL_VALID"]}}}
      """;

  public static byte[] fixedPlanning(String version) throws Exception {
    return fixedPlanning(version, FIXED_DEFINITION);
  }

  static byte[] fixedPlanning(String version, String definition) throws Exception {
    var contents = PackageFixtures.valid();
    contents.put("manifest.json", PackageFixtures.text(PackageFixtures.MANIFEST
        .replace("\"0.1.0\"", "\"" + version + "\"")
        .replace("example.Planner", "testplugin.PackagedFixedPlanningEntry")
        .replace("example.Factory", "testplugin.TrustedFactory")));
    contents.put("definition.json", PackageFixtures.text(definition));
    contents.put("schemas/config.schema.json", PackageFixtures.text("""
        {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
         "properties":{"drift":{"type":"boolean"}},"additionalProperties":false}
        """));
    return planningJar(contents, testplugin.PackagedFixedPlanningEntry.class);
  }

  private static byte[] planningJar(LinkedHashMap<String, byte[]> contents, Class<?> planner) throws Exception {
    return planningJar(contents,List.of(planner,testplugin.TrustedFactory.class));
  }

  static byte[] planningJar(LinkedHashMap<String, byte[]> contents, List<Class<?>> types) throws Exception {
    var classes = new LinkedHashMap<String, byte[]>();
    for (var type : types) {
      var path = type.getName().replace('.', '/') + ".class";
      try (var stream = type.getClassLoader().getResourceAsStream(path)) {
        classes.put(path, Objects.requireNonNull(stream).readAllBytes());
      }
    }
    contents.put("backend/operator.jar", PackageFixtures.jar(classes));
    return PackageFixtures.zip(contents);
  }

  static byte[] graphPlanning(String version) throws Exception {
    return graphPlanning(version,false);
  }

  static byte[] graphPlanning(String version,boolean workerSample) throws Exception {
    return graphPlanning(version,workerSample,false);
  }

  static byte[] graphPlanning(String version,boolean workerSample,boolean statistics) throws Exception {
    Class<?> factory = statistics ? testplugin.DeviceStatisticsFactory.class
        : workerSample ? testplugin.SampleWorkerFactory.class : testplugin.TrustedFactory.class;
    Class<?> planner = statistics ? testplugin.DeviceStatisticsPlanner.class : testplugin.GraphHttpPlanningEntry.class;
    return statistics ? graphPlanning(version,planner,factory,testplugin.DeviceStatisticsFactory.Statistics.class)
        : workerSample ? graphPlanning(version,planner,factory,testplugin.SampleWorkerFactory.Opened.class)
        : graphPlanning(version,planner,factory);
  }

  static byte[] pointDeviceStatistics() throws Exception {
    return graphPlanning("point-device-statistics-1", testplugin.PointDeviceStatisticsPlanner.class,
        testplugin.PointDeviceStatisticsFactory.class, testplugin.PointDeviceStatisticsFactory.BoundedStatistics.class,
        testplugin.DeviceStatisticsPlanner.class, testplugin.DeviceStatisticsFactory.class,
        testplugin.DeviceStatisticsFactory.Statistics.class);
  }

  static byte[] replacementWorker(String version) throws Exception {
    return graphPlanning(version,testplugin.GraphHttpPlanningEntry.class,testplugin.ReplacementSampleWorkerFactory.class,
        testplugin.SampleWorkerFactory.class,testplugin.SampleWorkerFactory.Opened.class);
  }

  static byte[] multipleSampleEffects(String version) throws Exception {
    return graphPlanning(version,testplugin.GraphHttpPlanningEntry.class,testplugin.MultipleSampleEffectsFactory.class,
        testplugin.MultipleSampleEffectsFactory.Copying.class,testplugin.SampleWorkerFactory.class,testplugin.SampleWorkerFactory.Opened.class);
  }

  static byte[] strictAsyncGraph(String version) throws Exception {
    return graphPlanning(version,testplugin.GraphHttpPlanningEntry.StrictAsync.class,testplugin.SampleWorkerFactory.class,
        testplugin.GraphHttpPlanningEntry.class,testplugin.SampleWorkerFactory.Opened.class);
  }

  static byte[] upsertGraph(String version) throws Exception {
    return graphPlanning(version,testplugin.GraphHttpPlanningEntry.Upsert.class,testplugin.SampleWorkerFactory.class,
        testplugin.GraphHttpPlanningEntry.class,testplugin.SampleWorkerFactory.Opened.class);
  }

  static byte[] typedTemperatureGraph(String version) throws Exception {
    return graphPlanning(version,testplugin.GraphHttpPlanningEntry.TypedTemperature.class,testplugin.TrustedFactory.class,
        testplugin.GraphHttpPlanningEntry.class);
  }

  static byte[] leakingWorker(String version) throws Exception {
    return graphPlanning(version,testplugin.GraphHttpPlanningEntry.class,testplugin.LeakingWorkerFactory.class,
        testplugin.LeakingWorkerFactory.Opened.class);
  }

  static byte[] pointTemperatureEndpoints() throws Exception {
    var contents = PackageFixtures.valid();
    contents.put("manifest.json", PackageFixtures.text(PackageFixtures.MANIFEST
        .replace("example.Planner", "testplugin.PointTemperatureEndpointPlanner")
        .replace("example.Factory", "testplugin.TrustedFactory")
        .replace("\"providedCapabilities\":[]", "\"providedCapabilities\":[\"PORT_DISCOVERY_V1\"]")));
    contents.put("schemas/config.schema.json", PackageFixtures.text("""
        {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
         "properties":{"role":{"enum":["source","sink"]},"kelvin":{"type":"boolean"}},
         "required":["role"],"additionalProperties":false}
        """));
    return planningJar(contents, testplugin.PointTemperatureEndpointPlanner.class);
  }

  private static byte[] graphPlanning(String version,Class<?> planner,Class<?> factory,Class<?>... dependencies) throws Exception {
    var contents = PackageFixtures.valid();
    String capabilities = planner == testplugin.PointDeviceStatisticsPlanner.class
        ? "\"PORT_DISCOVERY_V1\",\"WATERMARK_AWARE_V1\",\"BOUNDED_FINALIZE_BEFORE_TERMINAL\"" : "\"PORT_DISCOVERY_V1\"";
    contents.put("manifest.json", PackageFixtures.text(PackageFixtures.MANIFEST
        .replace("\"0.1.0\"", "\"" + version + "\"")
        .replace("example.Planner",planner.getName())
        .replace("example.Factory", factory.getName())
        .replace("\"providedCapabilities\":[]", "\"providedCapabilities\":[" + capabilities + "]")));
    String extraProperty = planner == testplugin.GraphHttpPlanningEntry.TypedTemperature.class
        ? ",\"inputVariant\":{\"enum\":[\"wrong-type\",\"wrong-unit\"]}" : "";
    String schema = """
        {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
         "properties":{"role":{"enum":["source","operator","sink"]}%s},"required":["role"],"additionalProperties":false}
        """.formatted(extraProperty);
    contents.put("schemas/config.schema.json", PackageFixtures.text(schema));
    var types=new ArrayList<Class<?>>(List.of(planner,factory));
    types.addAll(List.of(dependencies));
    return planningJar(contents,types);
  }
}
