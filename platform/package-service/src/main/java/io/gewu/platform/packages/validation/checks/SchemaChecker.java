package io.gewu.platform.packages.validation.checks;

import com.networknt.schema.*;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.*;
import java.io.*;
import java.util.*;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;

/** Restricted 2020-12 schema admission, not validation/normalization of business configuration. */
public final class SchemaChecker {
  public static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
  public static final String FIXED_STRING = "urn:gewu:wp01:schema:nonempty-string:1";
  private static final Set<String> KEYWORDS =
      Set.of(
          "$schema",
          "$ref",
          "$defs",
          "$vocabulary",
          "title",
          "description",
          "default",
          "examples",
          "type",
          "enum",
          "const",
          "properties",
          "required",
          "additionalProperties",
          "items",
          "prefixItems",
          "minItems",
          "maxItems",
          "uniqueItems",
          "minProperties",
          "maxProperties",
          "minimum",
          "maximum",
          "exclusiveMinimum",
          "exclusiveMaximum",
          "multipleOf",
          "minLength",
          "maxLength",
          "pattern",
          "format",
          "allOf",
          "anyOf",
          "oneOf",
          "not",
          "if",
          "then",
          "else",
          "dependentRequired");
  private static final Set<String> SINGLE =
      Set.of("additionalProperties", "items", "not", "if", "then", "else");
  private static final Set<String> ARRAYS = Set.of("prefixItems", "allOf", "anyOf", "oneOf");
  private static final Set<String> FORMATS =
      Set.of(
          "date-time",
          "date",
          "time",
          "uuid",
          "email",
          "hostname",
          "ipv4",
          "ipv6",
          "uri",
          "uri-reference");
  private static final Set<String> VOCABS =
      Set.of("core", "applicator", "validation", "meta-data", "format-annotation");
  // Only official bundled metaschemas can be loaded by the library. No package-controlled URI
  // reaches it.
  private static final Schema META =
      SchemaRegistry.withDefaultDialect(
              SpecificationVersion.DRAFT_2020_12,
              b ->
                  b.schemaRegistryConfig(SchemaRegistryConfig.builder().failFast(true).build())
                      .schemaLoader(
                          l ->
                              l.fetchRemoteResources(false)
                                  .allow(
                                      iri -> {
                                        String s = iri.toString();
                                        return s.equals(DIALECT)
                                            || Set.of(
                                                    "core",
                                                    "applicator",
                                                    "unevaluated",
                                                    "validation",
                                                    "meta-data",
                                                    "format-annotation",
                                                    "content")
                                                .stream()
                                                .anyMatch(
                                                    v ->
                                                        s.equals(
                                                            "https://json-schema.org/draft/2020-12/meta/"
                                                                + v));
                                      })))
          .getSchema(SchemaLocation.of(DIALECT));

  public void check(ArchiveIndex index, String root, ValidationProfile p, ValidationContext c)
      throws IOException {
    new Session(index, p, c, false).document(root);
  }

  /** 配置及可恢复扩展共享同一包的字节、引用和节点上限。 */
  public void checkAll(ArchiveIndex index, Collection<String> roots, ValidationProfile p,
      ValidationContext context) throws IOException {
    new Session(index, p, context, false).documents(roots);
  }

  /** Management-internal reuse of the admitted profile; no plugin public API or remote resolver. */
  public Map<String, String> checkedDocuments(ArchiveIndex index, String root, ValidationProfile p,
      ValidationContext c) throws IOException {
    var result = new LinkedHashMap<String,String>();
    checkedNodes(index,root,p,c,false).forEach((path,node) -> result.put(path,node.toString()));
    return Collections.unmodifiableMap(result);
  }

  /** 规划配置的字面量保持精确；安装和原预览继续使用原 profile 的数字解析。 */
  public Map<String, JsonNode> checkedPlanningDocuments(ArchiveIndex index, String root, ValidationProfile p,
      ValidationContext c) throws IOException {
    return checkedNodes(index,root,p,c,true);
  }

  private Map<String, JsonNode> checkedNodes(ArchiveIndex index, String root, ValidationProfile p,
      ValidationContext c, boolean exactNumbers) throws IOException {
    var session = new Session(index, p, c, exactNumbers);
    session.document(root);
    return Map.copyOf(session.documents);
  }

  private static final class Session {
    final ArchiveIndex index;
    final ValidationProfile p;
    final ValidationContext c;
    final boolean exactNumbers;
    final Map<String, JsonNode> documents = new HashMap<>();
    final Set<String> active = new HashSet<>(), done = new HashSet<>();
    int nodes;
    long jsonBytes, tokens;

    Session(ArchiveIndex index, ValidationProfile p, ValidationContext c, boolean exactNumbers) {
      this.index = index;
      this.p = p;
      this.c = c;
      this.exactNumbers = exactNumbers;
    }

    JsonNode load(String path) throws IOException {
      if (documents.containsKey(path)) return documents.get(path);
      JsonNode n;
      if (path.equals(FIXED_STRING))
        n = JsonDocuments.MAPPER.readTree("{\"type\":\"string\",\"minLength\":1}");
      else {
        if (!path.startsWith("schemas/") || !path.endsWith(".json"))
          fail("SCHEMA_REF", path, "", "Schema documents must remain in schemas/*.json");
        var entry = index.requireFile(path);
        if (entry.bytes() > p.schemaBytes() - jsonBytes)
          fail("SCHEMA_LIMIT", path, "", "Aggregate schema document byte budget exceeded");
        jsonBytes += entry.bytes();
        String json = JsonDocuments.text(entry, p);
        // Token scan before DOM allocation also budgets arbitrary annotation/default/enum trees.
        try (var parser = JsonDocuments.MAPPER.tokenStreamFactory().createParser(json)) {
          while (parser.nextToken() != null) {
            c.checkCancelled();
            if (++tokens > p.schemaTokens())
              fail("SCHEMA_LIMIT", path, "", "Aggregate schema JSON token budget exceeded");
          }
          n = exactNumbers
              ? JsonDocuments.MAPPER.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(json)
              : JsonDocuments.MAPPER.readTree(json);
        } catch (ValidationFailure e) {
          throw e;
        } catch (RuntimeException e) {
          fail(
              "JSON_INVALID", path, "", "Malformed, duplicate, trailing or over-limit schema JSON");
          return null;
        }
        if (n == null
            || !n.isObject()
            || !n.has("$schema")
            || !n.get("$schema").isString()
            || !DIALECT.equals(n.get("$schema").stringValue()))
          fail(
              "SCHEMA_DIALECT",
              path,
              "/$schema",
              "Each package schema document must declare Draft 2020-12");
      }
      documents.put(path, n);
      return n;
    }

    void document(String path) throws IOException {
      documents(List.of(path));
    }

    void documents(Collection<String> paths) throws IOException {
      for (String path : paths) walk(path, "", load(path), 0);
      // Check every referenced document, not only the selected fragment. Newly discovered
      // references are processed before a single bounded metaschema pass per document.
      while (true) {
        var pending = documents.keySet().stream().filter(k -> !done.contains(k + "#")).toList();
        if (pending.isEmpty()) break;
        for (String key : pending) walk(key, "", documents.get(key), 0);
      }
      for (var entry : documents.entrySet()) {
        c.checkCancelled();
        if (!META.validate(entry.getValue()).isEmpty())
          fail(
              "SCHEMA_SHAPE",
              entry.getKey(),
              "",
              "Schema keyword value violates Draft 2020-12 metaschema");
      }
    }

    void walk(String path, String pointer, JsonNode n, int depth) throws IOException {
      c.checkCancelled();
      String key = path + "#" + pointer;
      if (active.contains(key))
        fail(
            "SCHEMA_RECURSION",
            path,
            pointer,
            "Recursive schema references are not admitted in this profile");
      if (depth > p.refDepth())
        fail("SCHEMA_LIMIT", path, pointer, "Schema reference depth budget exceeded");
      if (done.contains(key)) return;
      if (++nodes > p.schemaNodes())
        fail("SCHEMA_LIMIT", path, pointer, "Schema node or reference depth budget exceeded");
      if (!n.isObject() && !n.isBoolean())
        fail("SCHEMA_SHAPE", path, pointer, "Schema must be object or boolean");
      active.add(key);
      if (n.isObject()) {
        for (String keyword : n.propertyNames())
          if (!KEYWORDS.contains(keyword))
            fail(
                "SCHEMA_KEYWORD",
                path,
                JsonDocuments.pointer(pointer, keyword),
                "Unknown or unadmitted semantic keyword");
        if (n.has("$schema")
            && (!n.get("$schema").isString() || !DIALECT.equals(n.get("$schema").stringValue())))
          fail("SCHEMA_DIALECT", path, pointer, "Dialect change is not admitted");
        if (n.has("$vocabulary")) {
          JsonNode vocab = n.get("$vocabulary");
          if (!vocab.isObject())
            fail("SCHEMA_VOCABULARY", path, pointer, "Vocabulary map required");
          for (var v : vocab.properties())
            if (!v.getValue().isBoolean()
                || VOCABS.stream()
                    .noneMatch(
                        x -> v.getKey().equals("https://json-schema.org/draft/2020-12/vocab/" + x)))
              fail(
                  "SCHEMA_VOCABULARY",
                  path,
                  pointer,
                  "Unknown vocabulary is not silently ignored, even when optional");
        }
        if (n.has("format")
            && (!n.get("format").isString() || !FORMATS.contains(n.get("format").stringValue())))
          fail(
              "SCHEMA_FORMAT",
              path,
              pointer,
              "Unsupported format; admitted formats are annotations only");
        if (n.has("pattern")) safePattern(path, pointer, n.get("pattern"));
        if (n.has("$ref")) {
          if (!n.get("$ref").isString())
            fail("SCHEMA_REF", path, pointer, "String reference required");
          String ref = n.get("$ref").stringValue();
          int hash = ref.indexOf('#');
          String file = hash < 0 ? ref : ref.substring(0, hash),
              fragment = hash < 0 ? "" : ref.substring(hash + 1);
          if (ref.contains("%")
              || (hash >= 0 && ref.indexOf('#', hash + 1) >= 0)
              || (!fragment.isEmpty() && !fragment.startsWith("/")))
            fail("SCHEMA_REF", path, pointer, "Only literal JSON Pointer fragments are admitted");
          try {
            // Reuse the T01 public Pointer invariant; Jackson's at() tolerates invalid ~ escapes.
            new io.gewu.platform.contracts.Diagnostic.Location(null, fragment, null);
          } catch (IllegalArgumentException e) {
            fail("SCHEMA_REF", path, pointer, "Malformed JSON Pointer escape in reference");
          }
          String target = path;
          if (!file.isEmpty()) {
            if (file.equals(FIXED_STRING)) target = file;
            else {
              String relative = ArchivePaths.validate(file, false, p);
              if (path.equals(FIXED_STRING))
                fail("SCHEMA_REF", path, pointer, "Host resource cannot address package data");
              target = path.substring(0, path.lastIndexOf('/') + 1) + relative;
              ArchivePaths.validate(target, false, p);
            }
          }
          JsonNode root = load(target);
          JsonNode selected;
          try {
            selected = fragment.isEmpty() ? root : root.at(fragment);
          } catch (IllegalArgumentException e) {
            fail("SCHEMA_REF", path, pointer, "Malformed JSON Pointer reference");
            return;
          }
          if (selected.isMissingNode())
            fail("SCHEMA_REF", path, pointer, "Reference target does not exist");
          walk(target, fragment, selected, depth + 1);
        }
        for (String map : List.of("properties", "$defs"))
          if (n.has(map))
            for (var field : n.get(map).properties())
              walk(
                  path,
                  JsonDocuments.pointer(JsonDocuments.pointer(pointer, map), field.getKey()),
                  field.getValue(),
                  depth + 1);
        for (String child : SINGLE)
          if (n.has(child))
            walk(path, JsonDocuments.pointer(pointer, child), n.get(child), depth + 1);
        for (String array : ARRAYS)
          if (n.has(array)) {
            int i = 0;
            for (JsonNode child : n.get(array))
              walk(
                  path,
                  JsonDocuments.pointer(
                      JsonDocuments.pointer(pointer, array), Integer.toString(i++)),
                  child,
                  depth + 1);
          }
      }
      active.remove(key);
      done.add(key);
    }

    void safePattern(String path, String pointer, JsonNode n) {
      if (!n.isString()) fail("SCHEMA_REGEX", path, pointer, "Pattern string required");
      String s = n.stringValue();
      // One anchored atom, optionally quantified. No groups, alternation, lookaround or
      // backreferences.
      if (s.length() > 128
          || !s.matches(
              "\\^(?:[a-zA-Z0-9_-]|\\[[a-zA-Z0-9_"
                  + " -]+\\])(?:[+*?]|\\{[0-9]{1,3}(?:,[0-9]{1,3})?\\})?\\$"))
        fail("SCHEMA_REGEX", path, pointer, "Pattern outside bounded single-atom anchored profile");
      try {
        java.util.regex.Pattern.compile(s);
      } catch (IllegalArgumentException e) {
        fail("SCHEMA_REGEX", path, pointer, "Invalid regular expression");
      }
    }

    void fail(String code, String path, String pointer, String message) {
      throw ValidationFailure.at(code, path.equals(FIXED_STRING) ? null : path, pointer, message);
    }
  }
}
