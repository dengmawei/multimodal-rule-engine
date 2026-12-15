package testplugin;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.sdk.*;
import io.gewu.platform.sdk.StateAccess.ValueState;
import java.io.IOException;
import java.nio.file.*;
import java.util.Map;

/** S2 验收算子。宿主管理按设备隔离的计数和最大值状态。 */
public final class DeviceStatisticsFactory implements OperatorFactory {
  @Override public Operator create(ResolvedNode node,OperatorContext context) {
    return new Statistics(context,context.state().value(node.stateDescriptors().get(0)),
        context.state().value(node.stateDescriptors().get(1)));
  }

  public record Statistics(OperatorContext context,ValueState count,ValueState maximum) implements Operator {
    @Override public void open() {
      try {
        count.read();
        throw new AssertionError("STATE_WAS_VISIBLE_OUTSIDE_CALLBACK");
      } catch (IllegalStateException expected) { mark("OPEN stat"); }
    }

    @Override public void onEvent(InputEvent input,OutputCollector output) {
      var event=input.event();
      if (!new Identity("devices").equals(context.current().keyDomain()) || !event.entityKey().equals(context.current().businessKey()))
        throw new AssertionError("DEVICE_KEY_BINDING_MISSING");
      // 同一设备的第一条事件使用该事件的值作为初始最大值，负温度也按真实值累计。
      var previousCount = count.read();
      long total = previousCount.present() ? ((Int64Value) previousCount.value()).value() : 0;
      var nextCount = new Int64Value(Math.incrementExact(total));

      var previousMax = maximum.read();
      var value = (DecimalValue) event.payload().values().get("value");
      var highest = previousMax.present()
          ? ((DecimalValue) previousMax.value()).value().max(value.value())
          : value.value();
      var max = new DecimalValue(highest);

      // 状态写入与追加输出属于同一计算候选，持久提交由宿主负责。
      count.update(nextCount);
      maximum.update(max);
      output.emit("out", new OutputRecord(event.recordKind(), event.entityKey(), event.eventTime(),
          new ObjectValue(Map.of("count", nextCount, "max", max, "trigger", new TextValue(event.eventId().value()))),
          event.quality(), new RecordChange.Append()));

      if (event.eventId().value().equals("e4")) {
        try {
          Files.createFile(Path.of(System.getProperty("java.io.tmpdir"),"sample-rollback-e4"));
          mark("ROLLBACK stat");
          throw new AssertionError("INJECTED_CALLBACK_FAILURE_AFTER_WRITES");
        } catch (FileAlreadyExistsException retry) {
          // 夹具只破坏首次计算候选，以便同一持久轮次重试。
        } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
      }
      mark("EVENT stat");
    }

    @Override public void close() { mark("CLOSE stat"); }

    private static void mark(String value) {
      try {
        Files.writeString(Path.of(System.getProperty("java.io.tmpdir"),"sample-worker-lifecycle.txt"),value+"\n",
            StandardOpenOption.CREATE,StandardOpenOption.APPEND);
      } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }
  }
}
