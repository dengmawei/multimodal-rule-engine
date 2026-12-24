import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.asset.PointProduction.*;
import java.util.List;

/** 每步独立 JVM。用同一原命令核对事务中断、提交重试与丢失回执后的只读查证。 */
class PointCommitProbe extends MultiRolePersistence {
  static void run(AssetManagement service, String step, String revision) {
    var registry = service.production();
    var input = new Input(new Key("P001", "P001.inlet"), Kind.VALUE, "inlet");
    var existing = new Write(new Key("P001", "spare"), "spare", "INT32", "个", false,
        "counter", "count", "1", List.of(input));
    var added = new Write(new Key("P002", "P002.dp"), "dp", "FLOAT64", "MPa", true,
        "publish", "delta", "1", List.of(input));
    var plan = new Plan("pressure", "7", revision, List.of(existing, added));
    var owner = new Publication(SPACE.value(), "mixed", plan);
    switch (step) {
      case "reserve" -> {
        equal(List.of(), registry.preview(WRITE, plan).issues());
        equal("UNBOUND", registry.detail(WRITE, existing.point()).source());
        reject("POINT_NOT_FOUND", () -> registry.detail(WRITE, added.point()));
        reject("REQUEST_NOT_FOUND", () -> registry.decide(WRITE, owner, Decision.UNKNOWN));
        equal(revision, service.directory(WRITE).directoryRevision());
        equal("RESERVED", registry.reserve(WRITE, owner));
      }
      case "commit" -> {
        equal("RESERVED", registry.decide(WRITE, owner, Decision.UNKNOWN));
        equal("RESERVED", registry.detail(WRITE, existing.point()).source());
        reject("POINT_WRITE_DENIED", () -> registry.boundWrites(WRITE, owner));
        reject("POINT_NOT_FOUND", () -> registry.detail(WRITE, added.point()));
        var another = new Publication(SPACE.value(), "competing", new Plan(
            "other", "1", service.directory(WRITE).directoryRevision(), List.of(existing)));
        reject("POINT_PRODUCER_CONFLICT", () -> registry.reserve(WRITE, another));
        equal("BOUND", registry.decide(WRITE, owner, Decision.COMMITTED));
      }
      case "recover" -> {
        equal("BOUND", registry.decide(WRITE, owner, Decision.UNKNOWN));
        equal(plan.writes(), registry.boundWrites(WRITE, owner));
        equal("BOUND", registry.detail(WRITE, existing.point()).source());
        equal("BOUND", registry.detail(WRITE, added.point()).source());
        reject("DECISION_CONFLICT", () -> registry.decide(WRITE, owner, Decision.ABORTED));
      }
      default -> throw new AssertionError(step);
    }
    System.out.println("PASS prebuilt + create " + step + " original revision " + revision);
  }
}
