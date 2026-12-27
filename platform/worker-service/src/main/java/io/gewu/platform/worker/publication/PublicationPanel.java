package io.gewu.platform.worker.publication;

import static io.gewu.platform.worker.publication.PublicationPlan.*;
import static io.gewu.platform.worker.publication.PublicationPlan.Mode.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.sdk.*;
import io.gewu.platform.worker.commit.DeliveryJournal;
import io.gewu.platform.worker.commit.PointStream;
import java.util.*;

/**
 * 一个已准入的源端口和一个业务键。宿主从冻结计划分别提供配置与已核权目录，
 * 不接受包指定的端点。绑定身份不含数组下标、兄弟配置或写者代次。
 */
public final class PublicationPanel {
  public enum Stage { FINAL_ONLY, UPDATES_AND_FINAL }

  /** fields 按目标字段名引用源字段。缺省只发布定稿，普通追加结果直接生效。 */
  public record Selection(Identity target, Revision revision, Mode mode, Stage stage,
                          Map<String, String> fields, Set<String> compare, long periodMillis, boolean repeat) {
    public Selection {
      List.of(target, revision, mode);
      stage = Objects.requireNonNullElse(stage, Stage.FINAL_ONLY);
      fields = Map.copyOf(fields);
      compare = Set.copyOf(compare);
      require(!fields.isEmpty() && fields.size() <= 64 && new HashSet<>(fields.values()).size() == fields.size(),
          "OUTPUT_TARGET_FIELDS");
      require((mode == ON_CHANGE) == !compare.isEmpty() && fields.keySet().containsAll(compare),
          "OUTPUT_COMPARE_FIELDS");
      require(mode == PERIODIC ? periodMillis > 0 : periodMillis == 0 && !repeat, "OUTPUT_PERIOD_CONFIG");
    }
  }

  record Lane(Identity id, Selection config, PackageDigest scope, ValueType.ObjectType shape,
              Map<String, String> units, PointStream.Binding point) {}

  final Partition partition;
  final BusinessKey key;
  final InputContracts.Binding source;
  final Identity port;
  final Map<String, Lane> lanes;
  final boolean revisions;

  public PublicationPanel(Partition partition, BusinessKey key, Identity panel, InputContracts.Binding source,
                          List<Selection> selections, Map<Identity, ResourceSnapshot> resources,
                          Map<Identity, PointStream.Binding> writes) {
    this.partition = partition;
    this.key = key;
    this.source = source;
    this.port = new Identity(source.upstreamPortId());
    var contract = source.contract();
    var changes = contract.changeSemantics();
    revisions = changes.modes().equals(Set.of(EventContract.ChangeMode.UPSERT));
    require(contract.recordKinds().size() == 1 && contract.timeSemantics().domain() == EventContract.TimeDomain.EVENT_TIME
        && (revisions ? changes.completeChanges() && changes.resultKeyFields().equals(List.of("resultId"))
            : changes.modes().equals(Set.of(EventContract.ChangeMode.APPEND))), "OUTPUT_SOURCE_MISMATCH");
    require(!selections.isEmpty(), "OUTPUT_BRANCH_REQUIRED");
    if (revisions) {
      for (var name : List.of("resultId", "stage", "start", "end", "asOf", "revision")) {
        var field = contract.fields().get(name);
        var type = name.equals("resultId") || name.equals("stage")
            ? ValueType.Primitive.STRING : ValueType.Primitive.INT64;
        require(field != null && field.required() && field.type() == type, "OUTPUT_WINDOW_CONTRACT");
      }
    }

    var expanded = new TreeMap<String, Lane>();
    var points = new HashSet<MultiRoleSnapshot.BusinessPointKey>();
    for (var selection : selections) {
      var target = selection.target();
      var binding = resources.get(target);
      var point = writes.get(target);
      var id = bindingId(panel, target);
      require(binding != null && binding.kind() == ResourceSnapshot.Kind.EXTERNAL_RESOURCE
          && binding.resourceId().equals(target) && OutputObjects.allowed(binding).contains(key.value())
          && binding.permittedActions().contains(point == null ? "result.publish" : "point.write"),
          "OUTPUT_FORBIDDEN");

      var resource = binding.description();
      require(text(resource, "spaceId").equals(partition.spaceId().value())
          && text(resource, "bindingRevision").equals(selection.revision().value()), "OUTPUT_BINDING_MISMATCH");
      if (point != null) {
        require(text(resource, "kind").equals("POINT") && selection.mode() == EVERY_RESULT
            && selection.stage() == Stage.FINAL_ONLY && selection.fields().keySet().equals(Set.of(point.field()))
            && point.target().equals(target) && point.node().equals(id) && point.revision().equals(selection.revision())
            && point.point().spaceId().equals(partition.spaceId()) && point.point().assetId().equals(key.value())
            && points.add(point.point()), "POINT_BINDING_MISMATCH");
      } else {
        require(Set.of("HTTP", "KAFKA").contains(text(resource, "kind")), "OUTPUT_BINDING_MISMATCH");
      }

      var specs = ((ObjectValue) resource.field("fields").value()).values();
      require(specs.keySet().equals(selection.fields().keySet()), "OUTPUT_TARGET_FIELDS");
      var types = new TreeMap<String, ValueType.FieldSpec>();
      var units = new TreeMap<String, String>();
      selection.fields().forEach((name, from) -> {
        new Identity(name);
        var field = contract.fields().get(from);
        require(field != null && field.required(), "OUTPUT_FIELD_MISSING");
        var type = field.type() instanceof ValueType.NullableType n ? n.type() : field.type();
        var spec = (ObjectValue) specs.get(name);
        var code = type instanceof ValueType.DecimalType d ? "DECIMAL:" + d.precision() + ":" + d.scale()
            : type instanceof ValueType.Primitive p ? p.name() : null;
        require(text(spec, "type").equals(code) && Objects.equals(field.unit(),
            spec.field("unit").present() ? text(spec, "unit") : null), "OUTPUT_FIELD_TYPE");
        types.put(name, new ValueType.FieldSpec(type, true));
        if (field.unit() != null) units.put(name, field.unit());
      });

      var scope = PlanningFingerprint.of("managed-publication-v1", List.of(partition.spaceId(), partition.runScope(),
          partition.stageId(), partition.partitionId(), key.domain(), key.value(), id, source.upstreamNodeId(), port,
          contract, target, selection.revision(), selection.mode(), selection.stage(), selection.fields(),
          selection.compare(), selection.periodMillis(), selection.repeat(), binding.contentDigest(), resource,
          point == null ? List.of() : List.of(point.point().businessPointId(), point.validMillis(),
              point.upstream().stream().map(p -> List.of(p.assetId(), p.businessPointId())).collect(
                  java.util.stream.Collectors.toSet()))));
      var lane = new Lane(id, selection, scope, new ValueType.ObjectType(types),
          Collections.unmodifiableMap(units), point);
      require(expanded.put(target.value(), lane) == null, "OUTPUT_DUPLICATE_BRANCH");
    }
    lanes = Collections.unmodifiableMap(expanded);
    PointStream.requireAcyclic(points());
  }

  public static Identity bindingId(Identity panel, Identity target) {
    return new Identity(PlanningFingerprint.of("output-binding-v1", List.of(panel, target)).value());
  }

  private static String text(ObjectValue object, String name) {
    if (object.values().get(name) instanceof TextValue text) return text.value();
    throw new IllegalArgumentException("OUTPUT_BINDING_MISMATCH");
  }

  public List<PointStream.Binding> points() {
    return lanes.values().stream().map(Lane::point).filter(Objects::nonNull).toList();
  }

  public List<DeliveryJournal.Binding> deliveries() {
    return lanes.values().stream().filter(l -> l.point() == null).map(l ->
        new DeliveryJournal.Binding(partition, source.upstreamNodeId(), port,
            l.config().target(), l.config().revision())).toList();
  }
}
