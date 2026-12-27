package io.gewu.platform.workbench.preview.trial;

import io.gewu.platform.contracts.*;
import io.gewu.platform.json.ManifestJsonCodec;
import io.gewu.platform.sdk.*;
import io.gewu.platform.verifier.PluginClassLoader;
import io.gewu.platform.workbench.graph.domain.GraphException;
import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 只读运维预置的受信包目录，不接收浏览器路径或上传文件。类加载隔离不提供不受信代码沙箱。 */
final class TrialPackages implements AutoCloseable {
  private final List<PluginClassLoader> loaders = new ArrayList<>();
  private final List<Path> files = new ArrayList<>();

  static byte[] read(Path file, int limit) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new GraphException("TRIAL_MATERIAL_MISSING", 409);
    try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      return bounded(input, limit);
    }
  }

  private static byte[] bounded(InputStream input, int limit) throws IOException {
    var bytes = input.readNBytes(limit + 1);
    if (bytes.length > limit) throw new GraphException("TRIAL_MATERIAL_LIMIT", 413);
    return bytes;
  }

  OperatorFactory load(Path root, PackageDigest digest, String type) throws IOException {
    var archive = read(root.resolve(digest.value().substring(7) + ".zip"), 4 * 1024 * 1024);
    TrialPlan.require(PackageDigest.ofBytes(archive).equals(digest), "TRIAL_PACKAGE_MISMATCH");
    var zip = Files.createTempFile("trial-", ".zip");
    files.add(zip);
    Files.write(zip, archive);
    try (var source = new ZipFile(zip.toFile())) {
      var manifest = new ManifestJsonCodec().read(new String(bounded(source.getInputStream(
          source.getEntry("manifest.json")), 65536), UTF_8));
      var entry = manifest.backend();
      TrialPlan.require(manifest.operatorType().equals(type) && entry.dependencyDirectory() == null
          && entry.entryJar().value().equals("backend/operator.jar"), "TRIAL_PACKAGE_MISMATCH");
      var jar = Files.createTempFile("trial-", ".jar");
      files.add(jar);
      Files.write(jar, bounded(source.getInputStream(source.getEntry(entry.entryJar().value())), 4 * 1024 * 1024));

      var loader = new PluginClassLoader(new URL[]{jar.toUri().toURL()});
      loaders.add(loader);
      var factory = loader.loadClass(entry.factoryClass()).asSubclass(OperatorFactory.class);
      TrialPlan.require(factory.getClassLoader() == loader, "TRIAL_PACKAGE_MISMATCH");
      return factory.getConstructor().newInstance();
    } catch (ReflectiveOperationException | LinkageError invalid) {
      throw new GraphException("TRIAL_PACKAGE_INVALID", 409);
    }
  }

  @Override public void close() throws IOException {
    IOException failure = null;
    for (var loader : loaders) {
      try { loader.close(); } catch (IOException ex) { failure = ex; }
    }
    for (var file : files) {
      try { Files.deleteIfExists(file); } catch (IOException ex) { failure = ex; }
    }
    if (failure != null) throw failure;
  }
}
