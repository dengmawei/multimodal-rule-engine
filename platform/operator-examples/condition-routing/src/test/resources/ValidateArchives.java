import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.validation.*;
import java.nio.file.*;

/** 用本轮包服务测试类路径做离线静态核验，避免给算子模块引入服务依赖。 */
class ValidateArchives {
  public static void main(String[] args) throws Exception {
    var validator = new StaticPackageValidator(ValidationProfile.defaults());
    var root = Path.of("target/packages");
    for (var name : new String[]{"named-condition", "condition-route"}) {
      var path = root.resolve(name + "-1.0.0.zip");
      var digest = new PackageDigest(Files.readString(root.resolve(path.getFileName() + ".digest")).strip());
      var validation = validator.validate(new PackageMaterial(name, () -> Files.newInputStream(path), digest),
          new ValidationContext(new Identity(name), root.toAbsolutePath(), () -> false));
      if (!validation.staticChecksPassed() || validation.inventory() == null)
        throw new AssertionError(validation.diagnostics());
      System.out.println(name + " " + digest.value() + " STATIC_OK");
    }
  }
}
