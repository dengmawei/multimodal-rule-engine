package io.gewu.platform.verifier;

import io.gewu.platform.sdk.OperatorPlanner;
import java.net.*;

/**
 * Dependency isolation for trusted code only. SDK is parent-owned; all other application classes
 * are hidden.
 */
public final class PluginClassLoader extends URLClassLoader {
  public PluginClassLoader(URL[] urls) {
    super(urls, ClassLoader.getPlatformClassLoader());
  }

  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    synchronized (getClassLoadingLock(name)) {
      Class<?> result = findLoadedClass(name);
      if (result == null) {
        if (name.startsWith("io.gewu.platform.sdk.")
            || name.startsWith("io.gewu.platform.contracts."))
          result = OperatorPlanner.class.getClassLoader().loadClass(name);
        else {
          try {
            result = getParent().loadClass(name);
          } catch (ClassNotFoundException notJdk) {
            result = findClass(name);
          }
        }
      }
      if (resolve) resolveClass(result);
      return result;
    }
  }
}
