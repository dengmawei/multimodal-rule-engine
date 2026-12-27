package io.gewu.platform.asset.persistence;

import io.gewu.platform.asset.AssetDirectory.Reference;
import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 写入使用稳定唯一键。命中旧键时由应用层核实存量内容，冲突不得覆盖。 */
public interface CatalogMapper extends DirectoryMapper, SourceCatalogMapper, ResourceMapper {
  String activity(@Param("space") String space, @Param("asset") String asset,
                  @Param("point") String point, @Param("binding") String binding);
  void putActivity(@Param("space") String space, @Param("asset") String asset, @Param("point") String point,
                   @Param("binding") String binding, @Param("body") String body);

  record Production(String requestId, String phase, String planBody, String previousRequestId,
                    String frozenPlanDigest) {}
  Production production(@Param("space") String space, @Param("request") String request);
  List<Production> activeProductions(@Param("space") String space, @Param("after") String after);
  List<Production> pendingProductions(@Param("space") String space, @Param("after") String after);
  void reserveProduction(@Param("space") String space, @Param("request") String request,
                         @Param("body") String body, @Param("previous") String previous,
                         @Param("digest") String digest);
  int supersedeProduction(@Param("space") String space, @Param("previous") String previous);
  void recordAbortedProduction(@Param("space") String space, @Param("request") String request,
                               @Param("body") String body, @Param("previous") String previous,
                               @Param("digest") String digest);
  int finishProduction(@Param("space") String space, @Param("request") String request,
                       @Param("phase") String phase);

  record Row(String deviceId, String path, String pointId) {}

  void ensureDirectory(@Param("space") String space);
  Boolean normalized(@Param("space") String space, @Param("lock") boolean lock);
  void edited(@Param("space") String space);

  record Legacy(String body, boolean normalized, boolean intact, long edits) {}
  List<String> spaces(@Param("after") String after);
  Legacy legacy(@Param("space") String space);
  void activate(@Param("space") String space);
  void restore(@Param("space") String space, @Param("body") String body);

  List<Reference> groupReferences(@Param("space") String space, @Param("ids") List<String> ids);
  record Frozen(String space, String groupId, String revision, String body) {}
  record Ownership(String space, String groupId, String owner, String revision,
                   String digest, boolean released) {}
  List<Frozen> snapshotsAfter(@Param("after") Frozen after);
  List<Ownership> ownersAfter(@Param("after") Ownership after);

  void ensureStream(@Param("ref") StreamRef ref, @Param("body") String body);
  String stream(@Param("ref") StreamRef ref);
  String declaration(@Param("space") String space, @Param("stream") String stream,
                     @Param("revision") String revision, @Param("parser") String parser);
  void ensureDevices(@Param("ref") StreamRef ref, @Param("devices") List<String> devices);
  List<String> devices(@Param("ref") StreamRef ref, @Param("after") String after, @Param("limit") int limit);
  void ensurePoints(@Param("ref") StreamRef ref, @Param("rows") List<Row> rows);
  List<Row> selectPoints(@Param("ref") StreamRef ref, @Param("devices") List<String> devices);
  List<Row> comparisonPoints(@Param("ref") StreamRef ref, @Param("limit") int limit);
  void ensureSnapshot(@Param("space") String space, @Param("groupId") String group,
                      @Param("revision") String revision, @Param("body") String body);
  String snapshot(@Param("space") String space, @Param("groupId") String group,
                  @Param("revision") String revision);
  void ensureHolder(@Param("ref") SnapshotRef ref, @Param("owner") String owner,
                    @Param("released") boolean released);
  Boolean released(@Param("ref") SnapshotRef ref, @Param("owner") String owner);
  void release(@Param("ref") SnapshotRef ref, @Param("owner") String owner);
}
