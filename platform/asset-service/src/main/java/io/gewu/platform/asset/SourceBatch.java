package io.gewu.platform.asset;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.json.SourceCatalogJsonCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/** 来源版本覆盖有序清单。传输分页和完全相同的重投不参与同版比对。 */
public final class SourceBatch {
  public static final int MAX_POINTS = 3200;
  private static final SourceCatalogJsonCodec CODEC = new SourceCatalogJsonCodec();

  private final Source source;
  private final Revision version;
  private final List<Entry> entries;

  public SourceBatch(Source source, List<Page> pages) {
    pages = List.copyOf(pages);
    var snapshot = SourceCatalog.assemble(source, pages);
    this.source = snapshot.source();
    version = snapshot.version();
    if (snapshot.points().size() > MAX_POINTS) throw new IllegalArgumentException("DIRECTORY_LIMIT");

    var ordered = new ArrayList<Entry>();
    int next = 1;
    for (var page : pages) {
      if (page.pageNumber() == next) {
        ordered.addAll(page.items());
        next++;
      }
    }
    entries = List.copyOf(ordered);
  }

  public Source source() { return source; }
  public Revision version() { return version; }
  public List<Entry> entries() { return entries; }

  public static SourceBatch local(Source source, Revision version, List<Entry> entries) {
    if (entries.isEmpty()) throw new IllegalArgumentException("EMPTY_BATCH");
    return new SourceBatch(source, pages(source, version, entries));
  }

  static SourceBatch read(Source source, String body) {
    return new SourceBatch(source, body.lines().map(CODEC::readPage).toList());
  }

  String body() {
    String body = pages(source, version, entries).stream().map(CODEC::writePage)
        .collect(Collectors.joining("\n"));
    if (body.getBytes(StandardCharsets.UTF_8).length > 4 * 1024 * 1024)
      throw new IllegalArgumentException("DIRECTORY_LIMIT");
    return body;
  }

  /** JSON 对象成员顺序可能随 JVM 改变。逐项核对契约值，仍然严格保留清单次序。 */
  void requireSame(SourceBatch other) {
    if (!source.equals(other.source)) throw new SecurityException();
    if (!version.equals(other.version)) throw new IllegalArgumentException("SNAPSHOT_CHANGED");
    if (!entries.equals(other.entries)) throw new IllegalArgumentException("SNAPSHOT_CONFLICT");
  }

  private static List<Page> pages(Source source, Revision version, List<Entry> entries) {
    var pages = new ArrayList<Page>();
    int size = entries.size();
    for (int start = 0; start < Math.max(1, size); start += 100) {
      pages.add(new Page(1, source, version, pages.size() + 1, 100, size,
          entries.subList(start, Math.min(start + 100, size))));
    }
    return pages;
  }
}
