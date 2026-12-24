package io.gewu.platform.worker.host;

import io.gewu.platform.contracts.*;
import io.gewu.platform.plan.*;
import io.gewu.platform.plan.SamplingTrial.*;
import io.gewu.platform.sdk.OperatorFactory;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.zip.ZipFile;

/** 只接受本机信任目录中按摘要预置的算子包。没有 RUN 引用，不借用正式取材、执行池或提交权限。 */
public final class SamplingTrialHost {
  private record Entry(Manifest manifest, OperatorFactory factory) {}
  private final Path packages;
  private final Semaphore slot = new Semaphore(1);

  public SamplingTrialHost(Path packages) {
    if (!packages.isAbsolute() || !Files.isDirectory(packages, LinkOption.NOFOLLOW_LINKS))
      throw new IllegalArgumentException("TRIAL_PACKAGES_REQUIRED");
    this.packages = packages;
  }

  public Evidence run(Command command) throws Exception {
    if (!slot.tryAcquire()) throw new IllegalStateException("TRIAL_BUSY");
    try {
      var plan = ExecutionPlanCodec.read(command.frozen());
      var nodes = SamplingTrial.scope(plan, command.selectedNodeId());
      var trial = new IsolatedSampling(command, plan, nodes);
      var loaded = new HashMap<PackageDigest, Entry>();
      try (var owner = new PassiveOperatorLoader.OwnedPreparation(Files.createTempDirectory("sampling-trial-"))) {
        for (var spec : nodes) {
          var node = spec.resolved();
          var digest = node.packageDigest();
          var entry = loaded.get(digest);
          if (entry == null) {
            entry = load(digest, owner);
            loaded.put(digest, entry);
          }
          SamplingTrial.require(entry.manifest().operatorType().equals(node.operatorType()), "TRIAL_PACKAGE_MISMATCH");
          trial.bind(spec, entry.manifest(), entry.factory(), owner);
        }

        // 所有 close 完成后才允许返回证据。任一回调或释放失败均不能签发部分成功。
        return trial.execute(plan);
      }
    } finally {
      slot.release();
    }
  }

  private Entry load(PackageDigest digest, PassiveOperatorLoader.OwnedPreparation owner) throws Exception {
    var path = packages.resolve(digest.value().substring(7) + ".zip");
    var copy = owner.file(".zip");
    try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = input.readNBytes((64 << 20) + 1);
      if (bytes.length > (64 << 20) || !digest.equals(PackageDigest.ofBytes(bytes)))
        throw new IOException("TRIAL_PACKAGE_MISMATCH");
      Files.write(copy, bytes);
    }
    try (var archive = new ZipFile(copy.toFile())) {
      var manifest = PassiveOperatorLoader.manifest(archive);
      return new Entry(manifest, PassiveOperatorLoader.factory(archive, manifest.backend(), owner));
    }
  }
}
