package io.gewu.platform.worker.host;

/** 在宿主调用期间绑定插件加载器，新线程默认继承其归属。退出时恢复调用线程。 */
final class PluginInvocationScope implements AutoCloseable {
  private final Thread thread=Thread.currentThread();
  private final ClassLoader previous=thread.getContextClassLoader();

  PluginInvocationScope(ClassLoader plugin) {
    thread.setContextClassLoader(plugin);
  }

  @Override public void close() {
    thread.setContextClassLoader(previous);
  }

  static boolean hasLiveThreads(ClassLoader owner) {
    for (var thread : Thread.getAllStackTraces().keySet()) {
      if (!thread.isAlive()) continue;
      for (var loader=thread.getContextClassLoader(); loader!=null; loader=loader.getParent())
        if (loader==owner) return true;
    }
    return false;
  }
}
