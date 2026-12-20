package io.gewu.platform.asset.persistence;

import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import io.gewu.platform.contracts.AssetBindingSnapshot.SnapshotRef;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 写入使用稳定唯一键。命中旧键时由应用层核实存量内容，冲突不得覆盖。 */
public interface CatalogMapper {
  record Row(String deviceId, String path, String pointId) {}

  void ensureDirectory(@Param("space") String space, @Param("body") String body);
  String directory(@Param("space") String space, @Param("lock") boolean lock);
  void saveDirectory(@Param("space") String space, @Param("body") String body);

  void ensureStream(@Param("ref") StreamRef ref, @Param("body") String body);
  String stream(@Param("ref") StreamRef ref);
  String declaration(@Param("space") String space, @Param("stream") String stream,
                     @Param("revision") String revision, @Param("parser") String parser);
  void ensureDevices(@Param("ref") StreamRef ref, @Param("devices") List<String> devices);
  List<String> devices(@Param("ref") StreamRef ref, @Param("after") String after, @Param("limit") int limit);
  void ensurePoints(@Param("ref") StreamRef ref, @Param("rows") List<Row> rows);
  List<Row> selectPoints(@Param("ref") StreamRef ref, @Param("devices") List<String> devices);
  void ensureSnapshot(@Param("space") String space, @Param("groupId") String group,
                      @Param("revision") String revision, @Param("body") String body);
  String snapshot(@Param("space") String space, @Param("groupId") String group,
                  @Param("revision") String revision);
  void ensureHolder(@Param("ref") SnapshotRef ref, @Param("owner") String owner,
                    @Param("released") boolean released);
  Boolean released(@Param("ref") SnapshotRef ref, @Param("owner") String owner);
  void release(@Param("ref") SnapshotRef ref, @Param("owner") String owner);
}
