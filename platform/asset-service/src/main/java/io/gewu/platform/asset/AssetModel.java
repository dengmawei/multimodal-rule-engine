package io.gewu.platform.asset;

import static io.gewu.platform.asset.AssetDirectory.*;

import io.gewu.platform.contracts.*;
import java.util.*;

/** 发布只追加定义。旧版可从模板的不可变前缀恢复，禁止借升级覆盖扩展点或重写绑定。 */
public final class AssetModel {
  private AssetModel() {}

  public record Attribute(String id, String type, String unit) {
    public Attribute {
      validatePoint(id, id, type, unit);
    }

    PublicValue parse(String value) {
      try {
        label(value);
        return switch (type) {
          case "INT32" -> new PublicValue.Int32Value(Integer.parseInt(value));
          case "INT64" -> new PublicValue.Int64Value(Long.parseLong(value));
          case "FLOAT64" -> {
            if (!value.matches("-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) throw new IllegalArgumentException();
            yield new PublicValue.Float64Value(Double.parseDouble(value));
          }
          case "BOOLEAN" -> {
            if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException();
            yield new PublicValue.BooleanValue(Boolean.parseBoolean(value));
          }
          default -> new PublicValue.TextValue(value);
        };
      } catch (IllegalArgumentException invalid) {
        throw failure("/attributes/" + id, "INVALID_ATTRIBUTE_VALUE");
      }
    }
  }

  public record Version(String templateId, String revision, int pointCount,
                        boolean allowExtensions, List<Attribute> attributes) {}
  public record ReleaseRequest(String id, String expectedRevision, List<Spec> points,
                               List<Attribute> attributes, boolean allowExtensions) {}
  public record Upgrade(String id, String expectedRevision, String templateRevision, List<Inherited> points) {}
  public record UpgradeResult(String id, String revision, String fromTemplate, String toTemplate,
                              List<String> added, List<String> retainedBindings,
                              List<String> pendingAttributes, List<String> affectedGroups) {}

  static Version publish(Template template, Version current, ReleaseRequest request) {
    checkRevision(request.expectedRevision(), template.revision());
    require(!request.points().isEmpty() || !request.attributes().isEmpty()
        || current.allowExtensions() != request.allowExtensions(), "/id", "EMPTY_RELEASE");

    var codes = new HashSet<String>();
    var ids = new HashSet<String>();
    for (var p : template.points()) {
      codes.add(p.pointCode());
      ids.add(p.templatePointId());
    }
    for (var p : request.points())
      require(codes.add(p.pointCode()) && ids.add(p.templatePointId()), "/points", "DUPLICATE_POINT");

    var attributes = new ArrayList<>(current.attributes());
    attributes.addAll(request.attributes());
    require(attributes.stream().map(Attribute::id).distinct().count() == attributes.size(),
        "/attributes", "DUPLICATE_ATTRIBUTE");
    return new Version(template.templateId(), next(template.revision()),
        template.points().size() + request.points().size(), request.allowExtensions(), List.copyOf(attributes));
  }

  static Version version(List<Version> versions, String id, String revision) {
    return versions.stream().filter(v -> v.templateId().equals(id) && v.revision().equals(revision))
        .findFirst().orElseThrow(() -> failure("/templateRevision", "TEMPLATE_VERSION_NOT_FOUND"));
  }

  static List<Point> additions(Template template, Asset asset, Version from, Version to, Upgrade request) {
    require(new Revision(to.revision()).compareTo(new Revision(from.revision())) > 0,
        "/templateRevision", "UPGRADE_REQUIRED");
    var codes = new HashSet<String>();
    asset.points().forEach(p -> codes.add(p.pointCode()));
    var mappings = new HashMap<String, String>();
    for (var p : request.points())
      require(mappings.put(p.templatePointId(), new Identity(p.businessPointId()).value()) == null,
          "/points", "DUPLICATE_POINT");
    var result = new ArrayList<Point>();
    for (var p : template.points().subList(from.pointCount(), to.pointCount())) {
      require(codes.add(p.pointCode()), "/points", "EXTENSION_CONFLICT");
      var business = mappings.remove(p.templatePointId());
      require(business != null, "/points", "POINT_SET_MISMATCH");
      result.add(new Point(business, p.templatePointId(), p.name(), p.pointCode(), p.type(), p.unit(), null));
    }
    require(mappings.isEmpty(), "/points", "POINT_SET_MISMATCH");
    return List.copyOf(result);
  }

  static void validate(Version version, Map<String, String> values) {
    for (var attribute : version.attributes()) {
      require(values.containsKey(attribute.id()), "/attributes/" + attribute.id(), "ATTRIBUTE_MISSING");
      attribute.parse(values.get(attribute.id()));
    }
    require(values.size() == version.attributes().size(), "/attributes", "UNEXPECTED_ATTRIBUTE");
  }
}
