import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Local evidence check. Reads private credentials; prints only counts and affected relative paths. */
class T05EvidenceScan {
  public static void main(String[] args) throws Exception {
    if (args.length != 3) throw new IllegalArgumentException("root, connections file, Nacos file required");
    Path root = Path.of(args[0]).toRealPath();
    var connections = load(Path.of(args[1]));
    var nacos = load(Path.of(args[2]));
    var secrets = List.of(required(connections, "jdbc.password"), required(connections, "s3.access-key"),
        required(connections, "s3.secret-key"), required(nacos, "password"));
    Set<String> extensions = Set.of("java", "md", "xml", "json", "log", "properties", "yml", "yaml",
        "txt", "js", "mjs", "cjs", "ts", "vue", "html", "css", "sql");
    int files = 0;
    var hits = new ArrayList<String>();
    try (var paths = Files.walk(root)) {
      for (Path path : paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
        Path relative = root.relativize(path);
        boolean excluded = false;
        for (Path segment : relative) {
          if (Set.of("target", "node_modules", ".git").contains(segment.toString())) excluded = true;
        }
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (excluded || dot < 0 || !extensions.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT))) continue;
        if (Files.size(path) > 32L * 1024 * 1024) throw new IllegalStateException("SCAN_FILE_LIMIT: " + relative);
        String text = Files.readString(path, StandardCharsets.UTF_8);
        files++;
        if (secrets.stream().anyMatch(text::contains)) hits.add(relative.toString());
      }
    }
    System.out.println("files=" + files + "; sensitiveValues=" + secrets.size() + "; matchingFiles=" + hits.size());
    for (String hit : hits) System.out.println("MATCH: " + hit);
    if (!hits.isEmpty()) throw new IllegalStateException("SENSITIVE_EVIDENCE_FOUND");
  }

  private static Properties load(Path path) throws Exception {
    var properties = new Properties();
    try (var input = Files.newBufferedReader(path, StandardCharsets.UTF_8)) { properties.load(input); }
    return properties;
  }

  private static String required(Properties properties, String key) {
    String value = properties.getProperty(key);
    if (value == null || value.length() < 8) throw new IllegalArgumentException("private credential missing/too short");
    return value;
  }
}
