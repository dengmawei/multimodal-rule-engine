package io.gewu.platform.contracts;

import io.gewu.platform.contracts.DataStreamContract.PointField;
import io.gewu.platform.contracts.DataStreamContract.Reading;
import io.gewu.platform.contracts.DataStreamContract.StreamRef;
import java.util.*;

/** 来源仅拥有设备、测点及其上报字段。业务资产、配对和授权均不随目录传输。 */
public final class SourceCatalog {
  private SourceCatalog() {}

  public record Source(Identity spaceId, Identity sourceInstanceId) {
    public Source {
      Checks.required(spaceId, "spaceId");
      Checks.required(sourceInstanceId, "sourceInstanceId");
    }

    public static Source of(StreamRef stream) {
      return new Source(stream.spaceId(), stream.sourceInstanceId());
    }
  }

  public record DeviceKey(Source source, Identity deviceId) {
    public DeviceKey {
      Checks.required(source, "source");
      Checks.required(deviceId, "deviceId");
    }
  }

  public record PointKey(DeviceKey device, Identity pointCode) {
    public PointKey {
      Checks.required(device, "device");
      Checks.required(pointCode, "pointCode");
    }

    public static PointKey of(Reading reading) {
      var source = Source.of(reading.source().stream());
      return new PointKey(new DeviceKey(source, reading.deviceId()), reading.field().pointCode());
    }
  }

  public record Entry(Identity deviceId, String deviceName, String pointName, PointField field) {
    public Entry {
      Checks.required(deviceId, "deviceId");
      Checks.text(deviceName, "deviceName");
      Checks.text(pointName, "pointName");
      Checks.required(field, "field");
    }

    public PointKey key(Source source) {
      return new PointKey(new DeviceKey(source, deviceId), field.pointCode());
    }
  }

  /** 固定每页测点数，尾页长度由总数决定。空目录也必须有第 1 页。 */
  public record Page(
      int formatVersion,
      Source source,
      Revision snapshotVersion,
      int pageNumber,
      int pageSize,
      int totalPoints,
      List<Entry> items) {
    public Page {
      if (formatVersion != 1) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
      Checks.required(source, "source");
      Checks.required(snapshotVersion, "snapshotVersion");
      if (pageSize < 1 || pageSize > 100)
        throw new PointContractException("/pageSize", "INVALID_PAGE_SIZE");
      if (totalPoints < 0) throw new PointContractException("/totalPoints", "INVALID_TOTAL");
      long start = (pageNumber - 1L) * pageSize;
      if (pageNumber < 1 || start >= Math.max(totalPoints, 1))
        throw new PointContractException("/pageNumber", "INVALID_PAGE_NUMBER");

      items = List.copyOf(items);
      if (items.size() != Math.min(pageSize, totalPoints - start))
        throw new PointContractException("/items", "INCOMPLETE_PAGE");
    }
  }

  /** 只有通过整批校验的候选版本才可交给同步方。空集合和缺失键本身没有删除语义。 */
  public static final class Snapshot {
    private final Source source;
    private final Revision version;
    private final Map<PointKey, Entry> points;

    private Snapshot(Page first, Map<PointKey, Entry> points) {
      source = first.source();
      version = first.snapshotVersion();
      this.points = Map.copyOf(points);
    }

    public Source source() { return source; }
    public Revision version() { return version; }
    public Map<PointKey, Entry> points() { return points; }

    public PointKey resolve(Reading reading) {
      var key = PointKey.of(reading);
      var entry = points.get(key);
      if (entry == null) throw new PointContractException("/deviceId", "UNKNOWN_SOURCE_POINT");
      if (!entry.field().equals(reading.field()))
        throw new PointContractException("/field", "FIELD_MISMATCH");
      return key;
    }
  }

  /** expected 来自已授权的来源登记。按请求顺序收页，重投必须逐项相同，断页整批作废。 */
  public static Snapshot assemble(Source expected, Iterable<Page> pages) {
    var accepted = new ArrayList<Page>();
    var points = new HashMap<PointKey, Entry>();
    var names = new HashMap<Identity, String>();
    var paths = new HashMap<Identity, Set<String>>();

    for (var page : pages) {
      if (!page.source().equals(expected))
        throw new PointContractException("/source", "SOURCE_MISMATCH");
      if (page.pageNumber() > accepted.size() + 1)
        throw new PointContractException("/pageNumber", "PAGE_GAP");
      if (!accepted.isEmpty()) {
        var first = accepted.get(0);
        if (!first.snapshotVersion().equals(page.snapshotVersion())
            || first.pageSize() != page.pageSize() || first.totalPoints() != page.totalPoints())
          throw new PointContractException("/snapshotVersion", "SNAPSHOT_CHANGED");
      }
      if (page.pageNumber() <= accepted.size()) {
        if (!page.equals(accepted.get(page.pageNumber() - 1)))
          throw new PointContractException("/pageNumber", "PAGE_CONFLICT");
        continue;
      }

      for (var entry : page.items()) {
        var name = names.putIfAbsent(entry.deviceId(), entry.deviceName());
        if (name != null && !name.equals(entry.deviceName()))
          throw new PointContractException("/items", "DEVICE_CONFLICT");
        if (points.putIfAbsent(entry.key(expected), entry) != null)
          throw new PointContractException("/items", "DUPLICATE_POINT");
        if (!paths.computeIfAbsent(entry.deviceId(), id -> new HashSet<>()).add(entry.field().fieldPath()))
          throw new PointContractException("/items", "DUPLICATE_FIELD");
      }
      accepted.add(page);
    }

    if (accepted.isEmpty() || points.size() != accepted.get(0).totalPoints())
      throw new PointContractException("/pageNumber", "PAGE_GAP");
    return new Snapshot(accepted.get(0), points);
  }

  /** 物理位置独立于解析修订，重读或换解析器不能产生第二份原始备份。 */
  public record Offset(Source source, int partition, long position) {
    public Offset {
      Checks.required(source, "source");
      if (partition < 0) throw new PointContractException("/partition", "INVALID_PARTITION");
      if (position < 0) throw new PointContractException("/position", "INVALID_POSITION");
    }
  }

  /** 原始 UTF-8 JSON 文本可解析失败，仍须保留来源位置和原文。 */
  public record RawRecord(int formatVersion, Offset offset, String payload) {
    public RawRecord {
      if (formatVersion != 1) throw new PointContractException("/formatVersion", "UNSUPPORTED_VERSION");
      Checks.required(offset, "offset");
      Checks.required(payload, "payload");
    }
  }
}
