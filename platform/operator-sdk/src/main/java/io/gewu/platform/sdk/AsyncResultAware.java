package io.gewu.platform.sdk;

/** 宿主确认终态可恢复后在原 Unit 开启此轮，回调可输出，不能再登记异步请求。 */
public interface AsyncResultAware {
  void onAsyncResult(AsyncResultEvent result, OutputCollector output);
}
