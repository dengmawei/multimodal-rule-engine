import io.gewu.platform.contracts.*;
import io.gewu.platform.verifier.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;

/** 在 verify 生成的独立发行目录复测固定旧包。只在临时副本上制造错误，不改动样本。 */
class LegacyRuntimeProbe {
  public static void main(String[] args) throws Exception {
    var runtime = RuntimeLayout.currentExplodedOrPlainJars();
    runtime.validate();
    var path = Path.of("src/test/resources/compatibility/periodic-asset-2.0.0.zip");
    var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
    if (!digest.value().equals("sha256:369f271c604584cfd0a9d7c8c090ec802253d880cdb35bf47e0fc9746b3c4478"))
      throw new AssertionError(digest);
    byte[] jar;
    try (var file = new ZipFile(path.toFile())) {
      jar = file.getInputStream(file.getEntry("backend/operator.jar")).readAllBytes();
    }

    for (String expected : List.of("ENTRY_OK", "JAR_INTEGRITY", "SDK_BINDING")) {
      var root = Files.createTempDirectory(Path.of("target"), "legacy").toAbsolutePath();
      Path input = root.resolve("request.bin"), output = root.resolve("result.bin");
      var actual = root.resolve("plugin.jar");
      Files.write(actual, jar);
      if (expected.equals("JAR_INTEGRITY")) Files.write(actual, new byte[]{0}, StandardOpenOption.APPEND);

      String entry = "io.gewu.examples.fields.PeriodicAsset";
      var request = new VerificationRequest(new Identity("periodic"), new Identity("test"), digest,
          expected.equals("SDK_BINDING") ? digest : runtime.sdkDigest(), PackageDigest.ofBytes(new byte[]{1}),
          entry, entry, List.of(new VerificationRequest.Jar("plugin.jar", PackageDigest.ofBytes(jar), jar.length)),
          List.of(), new VerificationRequest.SamplingBinding("periodic-asset", "2.0.0", "asset.periodic"));
      VerificationWire.writeRequest(input, request);

      var builder = new ProcessBuilder(runtime.javaExecutable().toString(), "-Xmx64m", "-cp", runtime.classpath(),
          VerifierMain.class.getName(), input.toString(), output.toString());
      var systemRoot = builder.environment().get("SystemRoot");
      builder.environment().clear();
      if (systemRoot != null) builder.environment().put("SystemRoot", systemRoot);
      var child = builder.directory(root.toFile()).start();
      try {
        if (!child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("timeout");
        var result = VerificationWire.readResult(output);
        System.out.println(result);
        boolean pass = expected.equals("ENTRY_OK");
        if (!result.code().equals(expected) || !result.packageDigest().equals(digest) || !result.loaderClosed()
            || result.constructedEntries() != (pass ? 2 : 0) || child.exitValue() != (pass ? 0 : 2)
            || result.remainingThreads() != 0 || (result.status() == VerificationResult.Status.PASS) != pass)
          throw new AssertionError(result);
      } finally {
        if (child.isAlive()) child.destroyForcibly();
      }
    }
  }
}
