package io.gewu.platform.verification;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.junit.jupiter.api.Assertions.*;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class EngineeringGuardsTest {
  @Test
  void eachBusinessMapperXmlQueriesOneTableWithoutJoins() throws Exception {
    var tables = java.util.regex.Pattern.compile(
        "(?im)\\b(?:FROM|JOIN|INSERT\\s+INTO)\\s+([a-z_][a-z_0-9]*)|(?:^|>)\\s*UPDATE\\s+([a-z_][a-z_0-9]*)");
    var joins = java.util.regex.Pattern.compile(
        "(?i)\\bJOIN\\b|\\bFROM\\s+[a-z_][a-z_0-9]*(?:\\s+(?:AS\\s+)?[a-z_][a-z_0-9]*)?\\s*,");
    var namespace = java.util.regex.Pattern.compile("<mapper\\s+namespace=\"([^\"]+)\"");
    var fragment = java.util.regex.Pattern.compile("(?s)<sql\\s+id=\"([^\"]+)\"[^>]*>(.*?)</sql>");
    var include = java.util.regex.Pattern.compile("<include\\s+refid=\"([^\"]+)\"\\s*/>");

    var violations = new ArrayList<String>();
    List<Path> mapperRoots;
    try (var modules = Files.list(SourcePolicy.root())) {
      mapperRoots = modules.map(module -> module.resolve("src/main/resources/mapper")).filter(Files::isDirectory).toList();
    }
    assertFalse(mapperRoots.isEmpty());
    for (Path root : mapperRoots) {
      try (var paths = Files.walk(root)) {
        var mappers = new LinkedHashMap<Path, String>();
        var fragments = new HashMap<String, String>();
        for (Path path : paths.filter(p -> p.toString().endsWith("Mapper.xml")).toList()) {
          String xml = Files.readString(path).replaceAll("(?s)<!--.*?-->", "");
          mappers.put(path, xml);
          var ns = namespace.matcher(xml);
          assertTrue(ns.find(), path.toString());
          var snippets = fragment.matcher(xml);
          while (snippets.find()) fragments.put(ns.group(1) + "." + snippets.group(1), snippets.group(2));
        }
        for (var mapper : mappers.entrySet()) {
          String xml = mapper.getValue();
          var ns = namespace.matcher(xml);
          assertTrue(ns.find());
          // 先展开 SQL 片段，防止把第二张表藏到另一个 XML 后绕过单表检查。
          for (int depth = 0; depth < 8 && include.matcher(xml).find(); depth++) {
            xml = include.matcher(xml).replaceAll(match -> {
              String id = match.group(1);
              String key = id.contains(".") ? id : ns.group(1) + "." + id;
              return java.util.regex.Matcher.quoteReplacement(fragments.getOrDefault(key, match.group()));
            });
          }
          assertFalse(include.matcher(xml).find(), "无法解析 SQL 片段：" + mapper.getKey());
          String sql = xml.replace("`", "");
          var names = new TreeSet<String>();
          var matches = tables.matcher(sql);
          while (matches.find()) {
            names.add((matches.group(1) == null ? matches.group(2) : matches.group(1)).toLowerCase(Locale.ROOT));
          }
          if (names.size() > 1 || joins.matcher(sql).find()) {
            violations.add(mapper.getKey().getFileName() + " " + names);
          }
        }
      }
    }
    assertEquals(List.of(), violations, "业务 Mapper 只访问一张表，跨表读取在应用事务中组装");
  }

  @Test
  void requiredServiceConfigurationHasAnExplicitFileEntry() throws Exception {
    // 防止新增必需配置只能从 Java 源码或临时启动脚本中才能发现。
    var keys = java.util.regex.Pattern.compile("getRequiredProperty\\(\"([^\"]+)\"\\)");
    for (String module : List.of("package-service", "workbench-service", "control-service", "worker-service")) {
      var config = new Properties();
      try (var reader = Files.newBufferedReader(SourcePolicy.root().resolve(module + "/src/main/resources/application.properties"))) {
        config.load(reader);
      }
      try (var paths = Files.walk(SourcePolicy.root().resolve(module + "/src/main/java"))) {
        for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
          var matcher = keys.matcher(Files.readString(path));
          while (matcher.find()) assertTrue(config.containsKey(matcher.group(1)),
              "Missing explicit configuration entry: " + module + " / " + matcher.group(1));
        }
      }
    }
  }
  @Test
  void businessTableNamesCannotContainDeliveryTaskNumbers() throws Exception {
    // 任务号属于实施记录，不属于业务数据模型。兼容迁移清单放 build-support，不能回流到 Mapper。
    for (String module : List.of("package-service", "workbench-service", "control-service", "asset-service", "worker-service")) {
      try (var paths = Files.walk(SourcePolicy.root().resolve(module + "/src/main/resources"))) {
        for (Path path : paths.filter(Files::isRegularFile).toList()) {
          if (!path.toString().endsWith(".xml") && !path.toString().endsWith(".sql")) continue;
          assertFalse(java.util.regex.Pattern.compile("(?i)\\bwp\\d+_t\\d+_[a-z_]+\\b")
              .matcher(Files.readString(path)).find(), "Business table contains task prefix: " + path);
        }
      }
    }
  }
  @Test
  void staticValidatorSourcesCannotLoadClassesOrLaunchProcesses() throws Exception {
    var parser =
        new com.github.javaparser.JavaParser(
            new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_17));
    Set<String> forbiddenCalls =
        Set.of(
            "forName",
            "loadClass",
            "defineClass",
            "newInstance",
            "getDeclaredConstructor",
            "getConstructor",
            "getSystemClassLoader",
            "exec");
    for (Path p : SourcePolicy.productionJavaFiles()) {
      String path = p.toString().replace('\\', '/');
      if (!path.contains("/packages/validation/")
          && !path.endsWith("/packages/loading/MaterialPreparer.java")
          && !path.endsWith("/packages/loading/PreparedMaterial.java")) continue;
      var unit = parser.parse(p).getResult().orElseThrow();
      for (var call : unit.findAll(com.github.javaparser.ast.expr.MethodCallExpr.class))
        assertFalse(
            forbiddenCalls.contains(call.getNameAsString()), p + ": " + call.getNameAsString());
      for (var creation : unit.findAll(com.github.javaparser.ast.expr.ObjectCreationExpr.class))
        assertFalse(
            creation.getTypeAsString().contains("ClassLoader")
                || creation.getTypeAsString().contains("ProcessBuilder"),
            p.toString());
    }
  }

  @Test
  void publicAndSdkBytecodeOnlyDependOnJdkAndPublicTypes() {
    classes()
        .should()
        .onlyDependOnClassesThat()
        .resideInAnyPackage("java..", "io.gewu.platform.contracts..", "io.gewu.platform.sdk..")
        .check(
            new ClassFileImporter()
                .importPackages("io.gewu.platform.contracts", "io.gewu.platform.sdk"));
  }

  @Test
  void sqlGuardRejectsAnnotationsAndSqlLiteralsButNotDocumentation() {
    assertFalse(
        SourcePolicy.violations("class X { @Select(\"select x from t\") void x(){} }").isEmpty());
    assertFalse(SourcePolicy.violations("class X { String q=\"UPDATE t SET x = ?\"; }").isEmpty());
    assertFalse(
        SourcePolicy.violations("class X { @SelectProvider(type=P.class) void x(){} }").isEmpty());
    assertTrue(
        SourcePolicy.violations(
                "/** SELECT x FROM t is forbidden */ class X { String action=\"UPLOAD\"; }")
            .isEmpty());
  }

  @Test
  void productionSourcesRespectSqlAndLayerBoundaries() throws Exception {
    for (Path p : SourcePolicy.productionJavaFiles())
      assertEquals(List.of(), SourcePolicy.violations(Files.readString(p)), p.toString());
  }

  @Test
  void publicModulesDoNotCarryUnusedFrameworkRuntimeDependencies() throws Exception {
    for (String module : List.of("contracts", "operator-sdk")) {
      Path tree = SourcePolicy.root().resolve(module + "/target/dependency-tree.txt");
      assertTrue(Files.exists(tree));
      for (String line : Files.readAllLines(tree))
        if (line.endsWith(":compile") || line.endsWith(":runtime"))
          assertTrue(line.contains("io.gewu.platform:contracts:"), line);
    }
  }
}
