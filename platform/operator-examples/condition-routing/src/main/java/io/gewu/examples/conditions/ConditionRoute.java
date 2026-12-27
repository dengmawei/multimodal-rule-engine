package io.gewu.examples.conditions;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.*;
import static io.gewu.platform.contracts.EventContract.ChangeMode.*;
import static io.gewu.platform.contracts.ValueType.Primitive.STRING;

/** 分支只观察命中的记录，不能主张拥有完整修订序列。来源版本随旁路记录保存。 */
public final class ConditionRoute extends ConditionPlan {
  private static final List<String> BRANCHES = List.of("matched", "unmatched", "unknown");

  @Override public PortShape describePorts(ConfigView config) {
    var data = config.value();
    keys(data, "", "kind", "condition");
    var kind = kind(data);
    var name = id(data, "condition", "");
    var fields = List.of(new PortContract.FieldRequirement(RESULT + name, STRING, false),
        new PortContract.FieldRequirement(REASON + name, STRING, false));
    var ports = new ArrayList<PortContract>();
    ports.add(port("in", kind, fields, Set.of(APPEND, UPSERT), false));
    for (var branch : BRANCHES) ports.add(port(branch, kind, fields, Set.of(APPEND), false));
    return new PortShape(ports);
  }

  @Override EventContract output(ObjectValue config, EventContract input) {
    var fields = new LinkedHashMap<>(input.fields());
    String name = id(config, "condition", "");
    check("condition.result".equals(fields.get(RESULT + name).meaning())
        && "condition.reason".equals(fields.get(REASON + name).meaning()), "/condition", "需要具名三态判断结果");
    if (input.changeSemantics().modes().contains(UPSERT)) {
      check(!fields.containsKey("sourceResultKey") && !fields.containsKey("sourceRevision"),
          "/in", "来源修订字段冲突");
      fields.put("sourceResultKey", stringField("来源结果键"));
      fields.put("sourceRevision", stringField("来源修订号"));
    }
    return new EventContract(new Identity("condition-branch"), input.recordKinds(), fields,
        input.keySemantics(), input.timeSemantics(), new EventContract.ChangeSemantics(Set.of(APPEND), List.of(), false),
        input.qualityCodes());
  }

  @Override public Operator create(ResolvedNode node, OperatorContext context) {
    String name = id(node.canonicalConfig().value(), "condition", "");
    return (Callback) (input, output) -> {
      var event = input.event();
      String branch = switch (text(event.payload(), RESULT + name, "")) {
        case "TRUE" -> "matched";
        case "FALSE" -> "unmatched";
        case "UNKNOWN" -> "unknown";
        default -> throw new IllegalArgumentException("无效的三态结果 " + name);
      };

      var value = event.value();
      if (event.change() instanceof RecordChange.Upsert update) {
        var fields = new LinkedHashMap<>(event.payload().values());
        fields.put("sourceResultKey", new TextValue(update.resultKey().value()));
        fields.put("sourceRevision", new TextValue(update.revision().value()));
        value = new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(),
            new ObjectValue(fields), event.quality(), new RecordChange.Append());
      } else if (!(event.change() instanceof RecordChange.Append)) {
        throw new IllegalArgumentException("不支持删除或撤回");
      }
      output.emit(branch, value);
    };
  }
}
