package testplugin;

import io.gewu.platform.sdk.*;
import io.gewu.platform.contracts.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.HashMap;

/** 已安装样本包的真实同步回调。测试夹具在私有目录另记调用次数。 */
public final class SampleWorkerFactory implements OperatorFactory {
  @Override public Operator create(ResolvedNode node,OperatorContext context) {
    return createBound(node,context,1);
  }

  static Operator createBound(ResolvedNode node,OperatorContext context,long increment) {
    if (!node.nodeId().equals(context.nodeId()) || !node.packageDigest().equals(context.packageDigest()))
      throw new IllegalArgumentException("MISMATCHED_CONTEXT");
    return new Opened(node.nodeId().value(),context,increment);
  }

  public static final class Opened implements Operator {
    private final String node;
    private final OperatorContext context;
    private final long increment;
    public Opened(String node,OperatorContext context,long increment) {
      this.node=node;
      this.context=context;
      this.increment=increment;
    }
    @Override public void open() { append("OPEN"); }
    @Override public void onEvent(InputEvent event,OutputCollector output) {
      var current=context.current();
      var input=event.event();
      if (current.kind()!=OperatorContext.Kind.EVENT || !current.businessKey().equals(input.entityKey())
          || current.watermark()!=null || !"in".equals(event.inputPortId())) throw new AssertionError("INVALID_CALLBACK_CONTEXT");
      long count=((PublicValue.Int64Value)input.payload().values().get("count")).value();
      var payload=new HashMap<>(input.payload().values());
      payload.put("count",new PublicValue.Int64Value(Math.addExact(count,increment)));
      if (node.equals("clean-a") && payload.get("temperature") instanceof PublicValue.DecimalValue temperature)
        payload.put("temperature",new PublicValue.DecimalValue(temperature.value().subtract(new BigDecimal("273.15"))));
      output.emit("out",new OutputRecord(input.recordKind(),input.entityKey(),input.eventTime(),
          new PublicValue.ObjectValue(payload),
          input.quality(),new RecordChange.Append()));
      append("EVENT");
    }
    @Override public void close() { append("CLOSE"); }
    private void append(String action) {
      try {
        Files.writeString(Path.of(System.getProperty("java.io.tmpdir"),"sample-worker-lifecycle.txt"),action+" "+node+"\n",
            StandardOpenOption.CREATE,StandardOpenOption.APPEND);
      } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }
  }
}
