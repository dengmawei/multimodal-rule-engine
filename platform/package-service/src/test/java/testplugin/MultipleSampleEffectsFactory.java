package testplugin;

import io.gewu.platform.contracts.OutputRecord;
import io.gewu.platform.contracts.PublicValue;
import io.gewu.platform.sdk.InputEvent;
import io.gewu.platform.sdk.Operator;
import io.gewu.platform.sdk.OperatorContext;
import io.gewu.platform.sdk.OperatorFactory;
import io.gewu.platform.sdk.OutputCollector;
import io.gewu.platform.sdk.ResolvedNode;
import java.util.HashMap;

/** 同一真实末级回调产生两条符合原端口契约的效果，用于区分输入吞吐与输出扇出。 */
public final class MultipleSampleEffectsFactory implements OperatorFactory {
  @Override public Operator create(ResolvedNode node,OperatorContext context) {
    var normal=SampleWorkerFactory.createBound(node,context,1);
    return node.nodeId().value().equals("clean-b") ? new Copying(normal) : normal;
  }

  public static final class Copying implements Operator {
    private final Operator delegate;

    Copying(Operator delegate) { this.delegate=delegate; }

    @Override public void open() { delegate.open(); }

    @Override public void onEvent(InputEvent event,OutputCollector output) {
      delegate.onEvent(event,(port,record)->{
        output.emit(port,record);
        var payload=new HashMap<>(record.payload().values());
        var count=(PublicValue.Int64Value)payload.get("count");
        payload.put("count",new PublicValue.Int64Value(Math.addExact(count.value(),10)));
        output.emit(port,new OutputRecord(record.recordKind(),record.entityKey(),record.eventTime(),
            new PublicValue.ObjectValue(payload),record.quality(),record.change()));
      });
    }

    @Override public void close() { delegate.close(); }
  }
}
