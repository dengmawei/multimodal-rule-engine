package io.gewu.platform.packages.admission;

import static org.mockito.Mockito.*;

import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.domain.InstallationStore;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.validation.ValidationProfile;
import io.gewu.platform.verifier.ProcessSupervisor;
import java.lang.reflect.*;
import java.nio.file.*;
import java.time.Duration;
import org.mybatis.spring.SqlSessionTemplate;

/**
 * Real separate coordinator JVM. Halts after real entry termination, before catalog publication.
 */
public final class CoordinatorCrashFixture {
  public static void main(String[] args) throws Exception {
    try (var env = new ExternalEnvironment(Path.of(args[0]))) {
      var mapper =
          new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds))
              .getMapper(InstallationMapper.class);
      var real = new MyBatisInstallationStore(mapper, env.mapper, env.tx);
      var cut =
          (InstallationStore)
              Proxy.newProxyInstance(
                  InstallationStore.class.getClassLoader(),
                  new Class<?>[] {InstallationStore.class},
                  (proxy, method, values) -> {
                    if (method.getName().equals("publish") && !args[7].equals("partial-cleanup")) {
                      if (args.length > 7 && args[7].equals("after-publication"))
                        method.invoke(real, values);
                      Files.writeString(
                          Path.of(args[6]), args.length > 7 ? args[7] : "before-publication");
                      Runtime.getRuntime().halt(66);
                    }
                    try {
                      return method.invoke(real, values);
                    } catch (InvocationTargetException e) {
                      throw e.getCause();
                    }
                  });
      var scope = new Scope(args[2], args[3]);
      var host = new HostWorkspace(
          Path.of(args[1]), "t05-coordinator-host", "t05-coordinator-workspace");
      if (args[7].equals("partial-cleanup")) {
        host = spy(host);
        doAnswer(invocation -> {
          var lease = spy((HostWorkspace.Lease) invocation.callRealMethod());
          doAnswer(cleanup -> {
            cleanup.callRealMethod();
            // Actual terminal plugin, durable cleanup authorization, then a mid-delete JVM halt.
            Files.delete(lease.processDirectory().resolve("request.bin"));
            Files.writeString(Path.of(args[6]), args[7]);
            Runtime.getRuntime().halt(66);
            return null;
          }).when(lease).authorizeProcessCleanup(any(), any());
          return lease;
        }).when(host).acquire(any());
      }
      var coordinator =
          new InstallationCoordinator(
              cut,
              env.store,
              env.objects,
              host,
              ValidationProfile.defaults(),
              Files.readAllBytes(Path.of(args[5])),
              new ProcessSupervisor(),
              "t05-coordinator-service",
              Duration.ofSeconds(10),
              4);
      long limit = System.nanoTime() + Duration.ofSeconds(25).toNanos();
      while (System.nanoTime() < limit) {
        coordinator.advance(scope, args[4]);
        Thread.sleep(25);
      }
      throw new IllegalStateException("fixture did not reach publication");
    }
  }
}
