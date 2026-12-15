package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.PackageDigest;
import java.io.*;
import java.nio.file.*;
import java.util.jar.*;
import org.junit.jupiter.api.Test;

class ArtifactsIT {
  @Test
  void everyConsumerEmbedsTheCurrentExecutionPlanArtifact() throws Exception {
    String library = "execution-plan-0.1.0-SNAPSHOT.jar";
    Path root = SourcePolicy.root();
    var expected = PackageDigest.ofBytes(Files.readAllBytes(root.resolve("execution-plan/target/" + library)));
    for (String module : new String[]{"control-service", "workbench-service", "worker-service"}) {
      Path jar = root.resolve(module + "/target/" + module + "-0.1.0-SNAPSHOT.jar");
      try (var archive = new JarFile(jar.toFile())) {
        var nested = archive.getJarEntry("BOOT-INF/lib/" + library);
        assertNotNull(nested, module);
        try (var stream = archive.getInputStream(nested)) {
          assertEquals(expected, PackageDigest.ofBytes(stream.readAllBytes()), module + " execution-plan");
        }
      }
    }
  }

  @Test
  void workerArtifactContainsExactSdkAndDoesNotEmbedAuthorityServices() throws Exception {
    Path jar = SourcePolicy.root().resolve("worker-service/target/worker-service-0.1.0-SNAPSHOT.jar");
    try (var archive = new JarFile(jar.toFile())) {
      assertEquals("io.gewu.platform.worker.WorkerServiceApplication",
          archive.getManifest().getMainAttributes().getValue("Start-Class"));
      assertTrue(archive.stream().anyMatch(entry -> entry.getName().startsWith("BOOT-INF/lib/operator-sdk-")));
      assertTrue(archive.stream().anyMatch(entry -> entry.getName().startsWith("BOOT-INF/lib/contracts-")));
      assertFalse(archive.stream().anyMatch(entry -> entry.getName().matches("BOOT-INF/lib/.*(control-service|workbench-service|package-service|minio|mysql).*")));
    }
  }

  @Test
  void controlArtifactOwnsOnlyItsMapperAndConfiguredServiceClients() throws Exception {
    Path jar = SourcePolicy.root().resolve("control-service/target/control-service-0.1.0-SNAPSHOT.jar");
    try (var archive = new JarFile(jar.toFile())) {
      assertEquals("io.gewu.platform.control.ControlServiceApplication",
          archive.getManifest().getMainAttributes().getValue("Start-Class"));
      assertNotNull(archive.getJarEntry("BOOT-INF/classes/mapper/RunStartMapper.xml"));
      assertNotNull(archive.getJarEntry("BOOT-INF/classes/application.properties"));
      assertTrue(archive.stream().anyMatch(entry -> entry.getName().startsWith("BOOT-INF/lib/execution-plan-")));
      assertFalse(archive.stream().anyMatch(entry -> entry.getName().matches("BOOT-INF/lib/.*(workbench-service|package-service|minio).*")));
    }
  }

  @Test
  void twoIndependentExecutableJarsHaveJava17EntrypointsAndOwnedPersistenceRuntime()
      throws Exception {
    for (String module : new String[] {"package-service", "workbench-service"}) {
      Path jar = SourcePolicy.root().resolve(module + "/target/" + module + "-0.1.0-SNAPSHOT.jar");
      assertTrue(Files.isRegularFile(jar));
      try (JarFile jf = new JarFile(jar.toFile())) {
        String main = jf.getManifest().getMainAttributes().getValue("Start-Class");
        assertNotNull(main);
        assertTrue(main.startsWith("io.gewu.platform."));
        assertEquals(
            "org.springframework.boot.loader.launch.JarLauncher",
            jf.getManifest().getMainAttributes().getValue("Main-Class"));
        try (DataInputStream in =
            new DataInputStream(
                jf.getInputStream(
                    jf.getJarEntry("BOOT-INF/classes/" + main.replace('.', '/') + ".class")))) {
          assertEquals(0xCAFEBABE, in.readInt());
          in.readUnsignedShort();
          assertEquals(61, in.readUnsignedShort());
        }
        assertTrue(jf.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/lib/nacos-client-")));
        for (String starter : new String[] {"config", "discovery"})
          assertTrue(
              jf.stream()
                  .anyMatch(
                      e ->
                          e.getName()
                              .startsWith(
                                  "BOOT-INF/lib/spring-cloud-starter-alibaba-nacos-"
                                      + starter
                                      + "-")));
        if (module.equals("workbench-service")) {
          assertTrue(jf.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/lib/execution-plan-")));
          for (String dependency : new String[] {"mybatis-", "mysql-connector-j-"})
            assertTrue(
                jf.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/lib/" + dependency)));
          assertFalse(
              jf.stream()
                  .anyMatch(
                      e ->
                          e.getName().matches("BOOT-INF/lib/.*minio.*")));
          assertNotNull(jf.getJarEntry("BOOT-INF/classes/mapper/PreviewSessionMapper.xml"));
          assertNull(jf.getJarEntry("BOOT-INF/classes/mapper/PreviewGrantMapper.xml"));
        }
        if (module.equals("package-service")) {
          assertFalse(jf.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/lib/execution-plan-")));
          for (String dependency : new String[] {"mybatis-", "mysql-connector-j-", "minio-"})
            assertTrue(
                jf.stream().anyMatch(e -> e.getName().startsWith("BOOT-INF/lib/" + dependency)));
        }
        String other = module.equals("package-service") ? "workbench-service" : "package-service";
        assertFalse(jf.stream().anyMatch(e -> e.getName().contains(other)));
      }
    }
  }
}
