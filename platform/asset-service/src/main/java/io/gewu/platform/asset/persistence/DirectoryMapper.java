package io.gewu.platform.asset.persistence;

import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 编辑目录的单表行。列表下标独立于稳定身份，保留成员、点与历史选择器的原始次序。 */
public interface DirectoryMapper {
  void advanceMemberships(@Param("space") String space, @Param("ids") List<String> ids);

  record TemplateRow(String templateId, String name, String revision) {}
  void insertTemplate(@Param("space") String space, @Param("rows") List<TemplateRow> rows);
  List<TemplateRow> templateRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countTemplate(@Param("space") String space);
  void clearTemplate(@Param("space") String space);
  List<String> pageTemplate(@Param("space") String space, @Param("after") String after, @Param("limit") int limit);

  record InstanceRow(String assetId, String name, String templateId,
      String templateRevision, String revision) {}
  void insertInstance(@Param("space") String space, @Param("rows") List<InstanceRow> rows);
  List<InstanceRow> instanceRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countInstance(@Param("space") String space);
  void clearInstance(@Param("space") String space);
  List<String> pageInstance(@Param("space") String space, @Param("after") String after, @Param("limit") int limit);
  int advanceInstance(@Param("space") String space, @Param("id") String id,
                      @Param("expected") String expected, @Param("revision") String revision);

  record GroupRow(String groupId, String revision) {}
  void insertGroup(@Param("space") String space, @Param("rows") List<GroupRow> rows);
  List<GroupRow> groupRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countGroup(@Param("space") String space);
  void clearGroup(@Param("space") String space);
  List<String> pageGroup(@Param("space") String space, @Param("after") String after, @Param("limit") int limit);
  int advanceGroup(@Param("space") String space, @Param("id") String id,
                      @Param("expected") String expected, @Param("revision") String revision);

  record SpecRow(String templateId, int positionIndex, String templatePointId,
      String name, String pointCode, String valueType,
      String unit) {}
  void insertSpec(@Param("space") String space, @Param("rows") List<SpecRow> rows);
  List<SpecRow> specRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countSpec(@Param("space") String space);
  void clearSpec(@Param("space") String space);
  List<String> ownersOfSpec(@Param("space") String space, @Param("ids") List<String> ids);

  record PointRow(String assetId, int positionIndex, String businessPointId,
      String templatePointId, String name, String pointCode,
      String valueType, String unit) {}
  void insertPoint(@Param("space") String space, @Param("rows") List<PointRow> rows);
  List<PointRow> pointRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countPoint(@Param("space") String space);
  void clearPoint(@Param("space") String space);
  List<String> ownersOfPoint(@Param("space") String space, @Param("ids") List<String> ids);

  record BindingRow(String assetId, String businessPointId, String sourceInstanceId,
      String streamId, String streamRevision, String parserRevision,
      String acquisitionPointId, String deviceId, String fieldPath,
      String bindingRevision) {}
  void insertBinding(@Param("space") String space, @Param("rows") List<BindingRow> rows);
  List<BindingRow> bindingRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countBinding(@Param("space") String space);
  void clearBinding(@Param("space") String space);
  int replaceBinding(@Param("space") String space, @Param("row") BindingRow row,
                     @Param("expected") String expected);

  record MemberRow(String groupId, int positionIndex, String assetId) {}
  void insertMember(@Param("space") String space, @Param("rows") List<MemberRow> rows);
  List<MemberRow> memberRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countMember(@Param("space") String space);
  void clearMember(@Param("space") String space);
  List<String> ownersOfMember(@Param("space") String space, @Param("ids") List<String> ids);
  int countRemoved(@Param("space") String space);
  void resetMembers(@Param("space") String space, @Param("id") String id);
  void assignMembers(@Param("space") String space, @Param("rows") List<MemberRow> rows);

  record VersionRow(String groupId, int positionIndex, String revision,
      String contentDigest) {}
  void insertVersion(@Param("space") String space, @Param("rows") List<VersionRow> rows);
  List<VersionRow> versionRows(@Param("space") String space, @Param("ids") List<String> ids);
  int countVersion(@Param("space") String space);
  void clearVersion(@Param("space") String space);
}
