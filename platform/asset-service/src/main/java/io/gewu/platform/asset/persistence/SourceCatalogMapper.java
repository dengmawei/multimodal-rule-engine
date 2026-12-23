package io.gewu.platform.asset.persistence;

import io.gewu.platform.contracts.SourceCatalog.Source;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface SourceCatalogMapper {
  record Preview(String version, String method, String declaration, String pages, boolean confirmed) {}
  record KnownPoint(String device, String code, String path, String type, String unit,
                    String deviceName, String pointName) {}

  void ensurePreview(@Param("source") Source source, @Param("item") Preview item);
  Preview preview(@Param("source") Source source, @Param("lock") boolean lock);
  void replacePreview(@Param("source") Source source, @Param("item") Preview item);
  void confirmPreview(@Param("source") Source source);
  List<KnownPoint> knownPoints(@Param("source") Source source, @Param("limit") int limit);
  void rememberPoints(@Param("source") Source source, @Param("points") List<KnownPoint> points);
}
