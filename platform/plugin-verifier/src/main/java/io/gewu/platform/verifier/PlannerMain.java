package io.gewu.platform.verifier;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.PlanningWire;
import io.gewu.platform.sdk.OperatorPlanner;
import io.gewu.platform.sdk.ManagedProfile;
import io.gewu.platform.contracts.ManifestCapabilityRegistry;
import java.io.*;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;

/** 仅由包服务拥有的设计期子进程调用。只加载 Planner，Factory 不构造。 */
public final class PlannerMain {
  private PlannerMain() {}

  public static void main(String[] args) {
    int status = 3;
    try {
      if (args.length != 2) throw new IOException("PLANNING_ARGUMENTS");
      Path root = Path.of(args[0]).toRealPath();
      Instant deadline = Instant.parse(args[1]);
      checkDeadline(deadline);
      startWatchdog(deadline);
      var prepared = VerificationWire.readRequest(root.resolve("staged-package.bin"));
      String payload = read(root.resolve("planning-request.json"));
      var request = PlanningWire.request(payload);
      if (!prepared.attemptId().equals(request.attemptId()) || !prepared.packageDigest().equals(request.packageDigest())
          || Runtime.version().feature() != 17 || !prepared.sdkDigest().equals(HostFingerprint.sdk()))
        throw new IOException("PLANNING_BINDING");
      var digest = PlanningWire.digest(payload);
      PlanningWire.Response response = execute(root,prepared,request,digest,deadline);
      String encoded;
      try { encoded = PlanningWire.write(response); }
      catch (io.gewu.platform.json.WireException invalid) {
        encoded = PlanningWire.write(NodePlanningPass.rejected(digest,request,"PLANNING_OUTPUT_LIMIT",List.of()));
      }
      checkDeadline(deadline);
      Files.writeString(root.resolve("planning-response.json"),encoded,
          StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
      checkDeadline(deadline);
      status = 0;
    } catch (Throwable rejected) {
      // 不把插件异常、公有值或私有路径写进子进程日志。
    }
    Runtime.getRuntime().halt(status);
  }

  private static PlanningWire.Response execute(Path root, VerificationRequest prepared,
      PlanningWire.Request request, PackageDigest digest, Instant deadline) {
    var thread = Thread.currentThread();
    var prior = thread.getContextClassLoader();
    try (var loader = new PluginClassLoader(checkedJars(root,prepared))) {
      checkDeadline(deadline);
      var type = Class.forName(prepared.plannerClass(),false,loader);
      if (type.getClassLoader() != loader || !OperatorPlanner.class.isAssignableFrom(type))
        return NodePlanningPass.rejected(digest,request,"PLANNER_SPI_MISMATCH",List.of());
      if (prepared.sampling() != null) {
        var factory = Class.forName(prepared.factoryClass(), false, loader);
        var mismatch = SamplingChecks.factoryMismatch(factory, prepared.sampling());
        if (mismatch != null) return NodePlanningPass.rejected(digest, request, mismatch, List.of());
      }
      thread.setContextClassLoader(loader);
      checkDeadline(deadline);
      var planner = (OperatorPlanner)type.getConstructor().newInstance();
      var response = NodePlanningPass.run(planner,request,digest);
      if (response.resolved() != null && ManagedProfile.requested(response.resolved())) {
        boolean grouped = response.resolved().requiredCapabilities()
            .contains(ManifestCapabilityRegistry.SAMPLING_GROUP_V1);
        var factory = Class.forName(prepared.factoryClass(), false, loader);
        if (factory.getClassLoader() != loader || grouped != (prepared.sampling() != null)
            || SamplingChecks.managedFactoryMismatch(factory, grouped) != null)
          return NodePlanningPass.rejected(digest, request, "MANAGED_CALLBACK_REQUIRED", List.of());
      }
      return response;
    } catch (NodePlanningPass.Rejected known) {
      return NodePlanningPass.rejected(digest,request,known.getMessage(),List.of());
    } catch (JarMismatch invalid) {
      return NodePlanningPass.rejected(digest,request,"PLANNING_JAR_INTEGRITY",List.of());
    } catch (Throwable failure) {
      return NodePlanningPass.rejected(digest,request,"PLANNER_CALLBACK_FAILED",List.of());
    } finally {
      thread.setContextClassLoader(prior);
    }
  }

  private static URL[] checkedJars(Path root, VerificationRequest prepared) throws IOException, NoSuchAlgorithmException {
    var urls = new ArrayList<URL>();
    for (var jar : prepared.jars()) {
      Path file = root.resolve(jar.fileName());
      if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file) != jar.size()) throw new JarMismatch();
      var digest = MessageDigest.getInstance("SHA-256");
      long bytes = 0;
      try (var stream = Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
        var buffer = new byte[8192];
        for (int count; (count = stream.read(buffer)) != -1;) {
          if ((bytes += count) > jar.size()) throw new JarMismatch();
          digest.update(buffer,0,count);
        }
      }
      if (bytes != jar.size() || !jar.digest().value().equals("sha256:" + HexFormat.of().formatHex(digest.digest())))
        throw new JarMismatch();
      urls.add(file.toUri().toURL());
    }
    return urls.toArray(URL[]::new);
  }

  private static final class JarMismatch extends IOException {}

  static String read(Path file) throws IOException {
    try (var stream = Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
      var bytes = stream.readNBytes(PlanningWire.MAX_BYTES + 1);
      if (bytes.length > PlanningWire.MAX_BYTES) throw new IOException("PLANNING_WIRE_LIMIT");
      return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }
  }

  private static void checkDeadline(Instant deadline) {
    if (!Instant.now().isBefore(deadline)) Runtime.getRuntime().halt(4);
  }

  private static void startWatchdog(Instant deadline) {
    var watchdog = new Thread(() -> {
      while (Instant.now().isBefore(deadline)) {
        try { Thread.sleep(20); }
        catch (InterruptedException ignored) { /* 宿主期限不由插件线程改变。 */ }
      }
      Runtime.getRuntime().halt(4);
    },"planner-deadline");
    watchdog.setDaemon(true);
    watchdog.start();
  }
}
