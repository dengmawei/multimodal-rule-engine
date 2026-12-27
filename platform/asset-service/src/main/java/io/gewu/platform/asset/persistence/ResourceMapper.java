package io.gewu.platform.asset.persistence;

import io.gewu.platform.asset.MeteringResources.Location;
import io.gewu.platform.asset.MeteringResources.Use;
import io.gewu.platform.contracts.AssetResourceRef;
import io.gewu.platform.contracts.AssetResourceRef.Kind;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 版本、分段、默认来源和持有记录各自单表寻址，写入方持有目录空间锁。 */
public interface ResourceMapper {
  record Header(String name, long startMillis, long endMillis, String digests) {}
  record Version(String kind, String resource, String version, String name, long start, long end) {}
  record Impact(long id, String kind, String resource, String version, String graph, String revision, String node) {}
  List<Version> resourceVersions(@Param("space") String space, @Param("after") Version after);
  List<Impact> activeResourceUses(@Param("space") String space, @Param("after") long after);
  record Segment(int index, String body) {}
  record DefaultRow(String kind, String id, String calendar, String version) {}
  record Hold(long id, String graph, String revision, String node, String locationKind,
              String location, String owner, String resource, String version, String sourceKind,
              String source, String selection, boolean released) {}

  Header header(@Param("ref") AssetResourceRef ref);
  String resourceBody(@Param("ref") AssetResourceRef ref);
  boolean hasResources(@Param("space") String space);
  void publishResource(@Param("ref") AssetResourceRef ref, @Param("header") Header header,
                       @Param("body") String body);
  void insertSegments(@Param("ref") AssetResourceRef ref, @Param("rows") List<Segment> rows);
  String segment(@Param("ref") AssetResourceRef ref, @Param("index") int index);

  List<DefaultRow> defaults(@Param("space") String space, @Param("locations") List<Location> locations);
  void setDefault(@Param("location") Location location, @Param("ref") AssetResourceRef ref);
  int removeDefault(@Param("space") String space, @Param("location") Location location);

  Hold hold(@Param("use") Use use, @Param("kind") Kind kind);
  void insertHold(@Param("use") Use use, @Param("ref") AssetResourceRef ref,
                  @Param("sourceKind") String sourceKind, @Param("source") String source,
                  @Param("selection") String selection, @Param("released") boolean released);
  void releaseHold(@Param("use") Use use, @Param("kind") Kind kind);
  List<Hold> impacts(@Param("ref") AssetResourceRef ref, @Param("after") long after);
}
