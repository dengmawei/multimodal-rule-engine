package io.gewu.platform.sdk;

/**
 * One object may serve many keys serially; business state belongs to managed state, never fields.
 */
public interface Operator {
  void open();

  void onEvent(InputEvent input, OutputCollector output);

  /** Local resource cleanup only; not a reliable-delivery callback or state-reset operation. */
  void close();
}
