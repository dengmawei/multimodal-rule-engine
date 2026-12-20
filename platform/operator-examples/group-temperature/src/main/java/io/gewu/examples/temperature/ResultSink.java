package io.gewu.examples.temperature;

import static io.gewu.examples.temperature.TemperaturePlanner.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import java.util.function.Consumer;

/** 每个触发都向已冻结的目标产生意图，保留原事件供宿主按结果身份去重。 */
public final class ResultSink {
  public static final class Planner extends TemperaturePlanner {
    public Planner() { super("output", "gewu.result.output"); }
  }

  public static final class Factory implements OperatorFactory {
    public Operator create(ResolvedNode node, OperatorContext context) {
      new Planner().verify(node, context);
      var config = context.config().value();
      var version = new Identity(text(config, "ruleVersion"));
      return new ReceiptOutput() {
        public void open() {}
        public void close() {}

        public void onResult(InputEvent input, Consumer<Intent> intents) {
          var result = input.event();
          require(input.inputPortId().equals("result") && result.recordKind().equals("group-mean")
              && result.entityKey().equals(result.payload().field("groupId").value())
              && result.payload().field("memberCount").value().equals(new Int32Value(2))
              && result.payload().field("mean").value() instanceof Float64Value);
          for (var item : list(config, "targets")) {
            var binding = (ObjectValue) item;
            intents.accept(new Intent(version, new Identity(text(binding, "id")),
                new Revision(text(binding, "bindingRevision")), result));
          }
        }
      };
    }
  }
}
