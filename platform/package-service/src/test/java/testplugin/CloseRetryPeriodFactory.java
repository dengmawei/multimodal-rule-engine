package testplugin;

import io.gewu.platform.sdk.*;

/** 验收专用包装器。取材、计算仍走原真实包；第一次释放故意拒绝。 */
public final class CloseRetryPeriodFactory implements OperatorFactory {
  @Override
  public Operator create(ResolvedNode node, OperatorContext context) {
    try {
      var type = Class.forName("io.gewu.examples.periodaggregate.PeriodAggregateFactory", true, getClass().getClassLoader());
      return new Fault(type.asSubclass(OperatorFactory.class).getConstructor().newInstance().create(node, context));
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("ACCEPTANCE_ORIGINAL_FACTORY_MISSING", failure);
    }
  }

  static final class Fault implements Operator, TimerAware, WatermarkAware {
    private final Operator delegate;
    private boolean attempted;

    Fault(Operator delegate) { this.delegate = delegate; }

    @Override
    public void open() { delegate.open(); }

    @Override
    public void onEvent(InputEvent input, OutputCollector output) { delegate.onEvent(input, output); }

    @Override
    public void onTimer(TimerEvent event, OutputCollector output) { ((TimerAware) delegate).onTimer(event, output); }

    @Override
    public void onWatermark(WatermarkEvent event, OutputCollector output) { ((WatermarkAware) delegate).onWatermark(event, output); }

    @Override
    public void close() {
      if (!attempted) {
        attempted = true;
        System.out.println("PERIOD_CLOSE_RETRY_FIXTURE firstFailure");
        throw new IllegalStateException("ACCEPTANCE_PERIOD_CLOSE_RETRY");
      }
      delegate.close();
      System.out.println("PERIOD_CLOSE_RETRY_FIXTURE released");
    }
  }
}
