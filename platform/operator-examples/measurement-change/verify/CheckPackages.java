import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.validation.*;
import java.nio.file.*;

/** 用包服务的原校验器复核交付件和旧包。只读本地制品，不上传、不写目录服务。 */
class CheckPackages {
  public static void main(String[] args) throws Exception {
    if (args.length == 0) throw new IllegalArgumentException("需要提供 ZIP 路径");
    var validator = new StaticPackageValidator(ValidationProfile.defaults());
    for (var arg : args) {
      var path = Path.of(arg);
      var digest = PackageDigest.ofBytes(Files.readAllBytes(path));
      var result = validator.validate(new PackageMaterial(path.getFileName().toString(),
          () -> Files.newInputStream(path), digest),
          new ValidationContext(new Identity("archive-check"), Path.of("target"), () -> false));
      if (!result.staticChecksPassed() || !result.report().packageDigest().equals(digest))
        throw new AssertionError(result.diagnostics());
      System.out.println(path.getFileName() + " static OK " + digest.value());
    }
  }
}
