package io.gewu.platform.verification;

import com.github.javaparser.*;
import com.github.javaparser.ast.expr.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Test-only guard. Scans Java AST, not comments. Complements review, not a proof against obfuscated
 * SQL.
 */
final class SourcePolicy {
  private static final Set<String> SQL_ANNOTATIONS =
      Set.of(
          "Select",
          "Insert",
          "Update",
          "Delete",
          "SelectProvider",
          "InsertProvider",
          "UpdateProvider",
          "DeleteProvider");
  private static final Pattern SQL =
      Pattern.compile(
          "(?is).*\\b(select\\s+.+?\\s+from|insert\\s+into|update\\s+\\S+\\s+set|delete\\s+from|merge\\s+into|create\\s+table|alter\\s+table|drop\\s+table)\\b.*");

  static Path root() {
    Path p = Path.of("").toAbsolutePath();
    while (p != null) {
      if (Files.isRegularFile(p.resolve("pom.xml")) && Files.isDirectory(p.resolve("contracts")))
        return p;
      p = p.getParent();
    }
    throw new IllegalStateException("reactor root not found");
  }

  static List<Path> productionJavaFiles() throws IOException {
    try (var files = Files.walk(root())) {
      return files
          .filter(
              p ->
                  p.toString().replace('\\', '/').contains("/src/main/java/")
                      && p.toString().endsWith(".java"))
          .toList();
    }
  }

  static List<String> violations(String source) {
    var parsed =
        new JavaParser(
                new ParserConfiguration()
                    .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17))
            .parse(source);
    if (!parsed.isSuccessful()) return List.of("unparseable Java source");
    var unit = parsed.getResult().orElseThrow();
    List<String> result = new ArrayList<>();
    for (var a : unit.findAll(AnnotationExpr.class))
      if (SQL_ANNOTATIONS.contains(a.getName().getIdentifier()))
        result.add("SQL annotation: " + a.getName());
    for (var expression : unit.findAll(Expression.class)) {
      String text = constantString(expression);
      if (text != null && SQL.matcher(text).matches()) result.add("inline SQL literal");
    }
    for (var call : unit.findAll(MethodCallExpr.class))
      if (Set.of("prepareStatement", "prepareCall", "createStatement")
          .contains(call.getNameAsString())) result.add("direct JDBC statement");
    for (var imp : unit.getImports())
      if (imp.getNameAsString().startsWith("org.springframework.jdbc.core."))
        result.add("direct JDBC template");
    return result;
  }

  private static String constantString(Expression e) {
    if (e instanceof StringLiteralExpr s) return s.asString();
    if (e instanceof TextBlockLiteralExpr t) return t.getValue();
    if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
      String a = constantString(b.getLeft()), c = constantString(b.getRight());
      if (a != null && c != null) return a + c;
    }
    return null;
  }
}
