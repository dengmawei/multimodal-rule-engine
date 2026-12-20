import com.mysql.cj.jdbc.MysqlDataSource;
import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.*;
import java.nio.file.*;
import java.util.*;

/** 分两个独立 JVM 模拟受信运行的持有与结算，保证跨修订重读不依赖内存。 */
class SnapshotHolder {
  public static void main(String[] args) throws Exception {
    var properties = new Properties();
    try (var input = Files.newInputStream(Path.of(args[0]))) {
      properties.load(input);
    }
    var source = new MysqlDataSource();
    source.setURL(properties.getProperty("jdbc.url"));
    source.setUser(properties.getProperty("jdbc.username"));
    source.setPassword(properties.getProperty("jdbc.password"));
    var catalog = new AssetCatalog(source);
    var space = new Identity(args[1]);
    var group = new Identity("G1");
    var scope = new ReadScope(space, Set.of(group));
    var ref = new SnapshotRef(space, group, new Revision("1"), new PackageDigest(args[2]));
    var holder = new AssetCatalog.Holder(space, new Identity("run-original"));

    if ("retain".equals(args[3])) {
      catalog.retain(scope, ref, holder);
      catalog.retain(scope, ref, holder);
      return;
    }

    var original = catalog.held(scope, ref, holder);
    if (!original.members().equals(List.of(new Identity("P101"), new Identity("P102"))))
      throw new AssertionError("original membership changed");
    try {
      catalog.held(new ReadScope(space, Set.of()), ref, holder);
      throw new AssertionError("revoked scope read");
    } catch (SecurityException denied) {
      if (!"SCOPE_DENIED".equals(denied.getMessage())) throw denied;
    }

    catalog.release(ref, holder);
    catalog.release(ref, holder);
    try {
      catalog.retain(scope, ref, holder);
      throw new AssertionError("late retain succeeded");
    } catch (IllegalStateException released) {
      if (!"SNAPSHOT_NOT_HELD".equals(released.getMessage())) throw released;
    }
  }
}
