package io.gewu.platform.control.ingress;

import io.gewu.platform.asset.CatalogSync.Method;
import io.gewu.platform.asset.SourceBatch;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.DataStreamContract.PointField;
import io.gewu.platform.contracts.SourceCatalog.*;
import io.gewu.platform.control.domain.RunStartException;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipInputStream;
import org.apache.commons.csv.CSVFormat;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 文件只能声明已授权来源的设备和字段。模板须逐列匹配，Excel 禁止执行公式或转换数值型标识。 */
public final class CatalogFile {
  private static final List<String> HEADER = List.of("formatVersion", "spaceId", "sourceInstanceId",
      "snapshotVersion", "deviceId", "deviceName", "pointCode", "pointName", "fieldPath", "type", "unit");
  private final Source source;
  private final List<Entry> entries = new ArrayList<>();
  private Revision version;
  private boolean header;

  private CatalogFile(Source source) {
    this.source = source;
  }

  public static SourceBatch read(Source source, Method method, InputStream input) throws IOException {
    var file = new CatalogFile(source);
    byte[] bytes = input.readNBytes(4 * 1024 * 1024 + 1);
    if (bytes.length > 4 * 1024 * 1024) throw new RunStartException("DIRECTORY_LIMIT", 413);
    try {
      switch (method) {
        case CSV -> file.csv(bytes);
        case XLSX -> file.excel(bytes);
        default -> throw invalid();
      }
    } catch (SecurityException | RunStartException known) {
      throw known;
    } catch (IOException | RuntimeException invalid) {
      throw invalid();
    }
    if (file.entries.isEmpty()) throw invalid();
    return SourceBatch.local(source, file.version, file.entries);
  }

  private void csv(byte[] bytes) throws IOException {
    var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    if (text.startsWith("\uFEFF")) text = text.substring(1);
    try (var rows = CSVFormat.RFC4180.parse(new StringReader(text))) {
      for (var row : rows) accept(row.toList());
    }
  }

  private void excel(byte[] bytes) throws IOException {
    // 限制整个工作簿展开量及部件数，避免仅限制上传大小后在内存中无限展开。
    try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
      var buffer = new byte[8192];
      int remaining = 16 * 1024 * 1024;
      int parts = 0;
      while (zip.getNextEntry() != null) {
        if (++parts > 128) throw invalid();
        for (int n; (n = zip.read(buffer)) != -1; ) {
          if ((remaining -= n) < 0) throw new RunStartException("DIRECTORY_LIMIT", 413);
        }
      }
    }
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      if (book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty()
          || book.getNumberOfSheets() != 1 || !"catalog".equals(book.getSheetName(0))) throw invalid();

      int index = 0;
      for (var row : book.getSheetAt(0)) {
        if (row.getRowNum() != index++ || row.getLastCellNum() != HEADER.size()) throw invalid();
        var values = new ArrayList<String>();
        for (int i = 0; i < HEADER.size(); i++) {
          var cell = row.getCell(i);
          if (cell == null || cell.getCellType() != CellType.STRING) throw invalid();
          values.add(cell.getStringCellValue());
        }
        accept(values);
      }
    }
  }

  private void accept(List<String> row) {
    if (!header) {
      if (!HEADER.equals(row)) throw invalid();
      header = true;
      return;
    }
    if (entries.size() == SourceBatch.MAX_POINTS) throw new RunStartException("DIRECTORY_LIMIT", 413);
    if (row.size() != HEADER.size() || !"1".equals(row.get(0))) throw invalid();
    if (!source.spaceId().value().equals(row.get(1)) || !source.sourceInstanceId().value().equals(row.get(2)))
      throw new SecurityException();
    if (version == null) version = new Revision(row.get(3));
    if (!version.value().equals(row.get(3))) throw new RunStartException("SNAPSHOT_CHANGED", 409);

    var field = new PointField(row.get(8), new Identity(row.get(6)), ValueType.Primitive.valueOf(row.get(9)),
        row.get(10));
    entries.add(new Entry(new Identity(row.get(4)), row.get(5), row.get(7), field));
  }

  private static RunStartException invalid() {
    return new RunStartException("INVALID_CATALOG_FILE", 400);
  }
}
