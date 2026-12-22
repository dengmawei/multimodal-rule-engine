package io.gewu.platform.verifier;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.*;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;

/**
 * Dedicated child entry. Do not invoke in a service JVM. No business operation or plugin close is
 * called.
 */
public final class VerifierMain {
  private VerifierMain() {}

  public static void main(String[] args) {
    int exit = 3;
    try {
      if (args.length != 2 && args.length != 3) throw new IOException("ARGUMENTS");
      Path requestPath = Path.of(args[0]).toAbsolutePath().normalize();
      Path resultPath = Path.of(args[1]).toAbsolutePath().normalize();
      if (!requestPath.getParent().equals(resultPath.getParent()))
        throw new IOException("ATTEMPT_ROOT");
      var request = VerificationWire.readRequest(requestPath);
      if (args.length == 3) {
        Instant deadline = Instant.parse(args[2]);
        Path root = requestPath.getParent();
        ProcessReceipt.write(
            root.resolve("child.hello"), ProcessReceipt.identity(request, ProcessHandle.current()));
        Thread watchdog =
            new Thread(
                () -> {
                  while (Instant.now().isBefore(deadline)) {
                    try {
                      Thread.sleep(20);
                    } catch (InterruptedException ignored) {
                    }
                  }
                  Runtime.getRuntime().halt(4);
                },
                "t04-host-deadline");
        watchdog.setDaemon(true);
        watchdog.start();
        while (!Files.exists(root.resolve("execute.gate"))) {
          if (Files.exists(root.resolve("cancel.intent"))) throw new IOException("CANCELLED");
          Thread.sleep(10);
        }
        if (!request
            .attemptId()
            .value()
            .equals(ProcessReceipt.read(root.resolve("execute.gate")).getProperty("attempt")))
          throw new IOException("GATE_IDENTITY");
        if (Files.exists(root.resolve("cancel.intent"))) throw new IOException("CANCELLED");
      }
      var result = verify(request, requestPath.getParent());
      VerificationWire.writeResult(resultPath, result);
      exit = result.status() == VerificationResult.Status.PASS ? 0 : 2;
    } catch (Throwable failure) {
      // No plugin exception text or environment is copied into protocol/logs.
    }
    System.exit(exit);
  }

  private static VerificationResult verify(VerificationRequest r, Path root) {
    String code = "ENTRY_OK";
    int constructed = 0, remaining = 0;
    boolean closed = true;
    PluginClassLoader loader = null;
    Set<Long> before = null;
    ClassLoader previousContextLoader = Thread.currentThread().getContextClassLoader();
    try {
      if (Runtime.version().feature() != 17) throw new Rejected("JAVA_RELEASE");
      if (!r.sdkDigest().equals(HostFingerprint.sdk())) throw new Rejected("SDK_BINDING");
      var urls = new ArrayList<URL>();
      for (var jar : r.jars()) {
        Path file = root.resolve(jar.fileName());
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != jar.size())
          throw new Rejected("JAR_INTEGRITY");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long count = 0;
        try (var in = Files.newInputStream(file)) {
          byte[] buffer = new byte[8192];
          int n;
          while ((n = in.read(buffer)) != -1) {
            if ((count += n) > jar.size()) throw new Rejected("JAR_INTEGRITY");
            digest.update(buffer, 0, n);
          }
        }
        if (count != jar.size()
            || !jar.digest()
                .equals(new PackageDigest("sha256:" + HexFormat.of().formatHex(digest.digest()))))
          throw new Rejected("JAR_INTEGRITY");
        urls.add(file.toUri().toURL());
      }
      loader = new PluginClassLoader(urls.toArray(URL[]::new));
      closed = false;
      Class<?> planner = Class.forName(r.plannerClass(), false, loader);
      Class<?> factory = Class.forName(r.factoryClass(), false, loader);
      Constructor<?> plannerConstructor = entry(planner, OperatorPlanner.class, loader);
      Constructor<?> factoryConstructor = entry(factory, OperatorFactory.class, loader);
      var mismatch = SamplingChecks.factoryMismatch(factory, r.sampling());
      if (mismatch != null) throw new Rejected(mismatch);
      var constructors = new ArrayList<Constructor<?>>(List.of(plannerConstructor, factoryConstructor));
      // 完成所有入口的类型核对后才执行构造。业务回调、读资源和自定义编码留给部署宿主。
      for (var extension : r.extensions()) {
        var spi = switch (extension.kind()) {
          case CODEC -> PublicValueCodec.class;
          case ASYNC_OPERATION -> PackageAsyncExecutor.class;
        };
        constructors.add(entry(Class.forName(extension.className(), false, loader), spi, loader));
      }
      before = threads();
      Thread.currentThread().setContextClassLoader(loader);
      code = "ENTRY_CONSTRUCTION";
      for (var constructor : constructors) {
        constructor.newInstance();
        constructed++;
      }
      code = "ENTRY_OK";
    } catch (Rejected rejection) {
      code = rejection.code;
    } catch (InvocationTargetException | ExceptionInInitializerError construction) {
      code = "ENTRY_CONSTRUCTION";
    } catch (Throwable failure) {
      if (!code.equals("ENTRY_CONSTRUCTION")) code = "ENTRY_LINKAGE";
    } finally {
      Thread.currentThread().setContextClassLoader(previousContextLoader);
      if (before != null) {
        var after = threads();
        after.removeAll(before);
        remaining = after.size();
      }
      if (loader != null)
        try {
          loader.close();
          closed = true;
        } catch (IOException failure) {
          code = "LOADER_CLOSE";
        }
    }
    if (remaining > 0) code = "CONSTRUCTOR_RESOURCE_LEAK";
    return new VerificationResult(
        r.attemptId(),
        r.spaceId(),
        r.packageDigest(),
        r.sdkDigest(),
        r.validationProfileDigest(),
        code.equals("ENTRY_OK") ? VerificationResult.Status.PASS : VerificationResult.Status.FAIL,
        code,
        constructed,
        closed,
        remaining,
        Runtime.version().toString(),
        Set.of(
            "BUSINESS_CALLBACKS",
            "PLANNER_SEMANTICS",
            "WORKER_EXECUTION",
            "STATE_RECOVERY",
            "CONNECTION_SIDE_EFFECTS"));
  }

  private static Constructor<?> entry(Class<?> type, Class<?> spi, ClassLoader loader)
      throws ReflectiveOperationException, Rejected {
    if (!spi.isAssignableFrom(type)
        || type.getClassLoader() != loader
        || !Modifier.isPublic(type.getModifiers())
        || Modifier.isAbstract(type.getModifiers())) throw new Rejected("SPI_TYPE");
    for (var required : spi.getMethods()) {
      var actual = type.getMethod(required.getName(), required.getParameterTypes());
      if (Modifier.isAbstract(actual.getModifiers())
          || Modifier.isStatic(actual.getModifiers())
          || !required.getReturnType().isAssignableFrom(actual.getReturnType()))
        throw new Rejected("SPI_METHOD");
    }
    return type.getConstructor();
  }

  private static Set<Long> threads() {
    var result = new HashSet<Long>();
    for (var thread : Thread.getAllStackTraces().keySet())
      if (thread.isAlive()) result.add(thread.getId());
    return result;
  }

  private static final class Rejected extends Exception {
    final String code;

    Rejected(String code) {
      this.code = code;
    }
  }
}
