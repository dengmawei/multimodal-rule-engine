package io.gewu.platform.packages.admission;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.domain.Admission;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import java.nio.file.*;
import java.util.UUID;

/** Real process crash at a persisted cut point, used only by opt-in integration tests. */
public final class AdmissionCrashProbe {
  public static void main(String[] args) throws Exception {
    try (var e = new ExternalEnvironment(Path.of(args[0]))) {
      var s = new Scope("t02-test-tenant-a", "t02-test-org-a1");
      String op = UUID.randomUUID().toString(), attempt = UUID.randomUUID().toString();
      byte[] bytes = {10, 20, 30};
      var a =
          new Admission(
              op,
              UUID.randomUUID().toString(),
              s.tenantId(),
              s.orgId(),
              s.spaceId(),
              "t02-test-uploader",
              "PACKAGE_UPLOAD",
              UUID.randomUUID().toString(),
              null,
              null,
              Admission.AWAITING,
              null,
              null,
              null,
              null,
              null,
              null,
              0,
              null);
      e.store.begin(a, null);
      String key = s.spaceId() + "/" + op + "/" + attempt + ".zip";
      String digest = PackageDigest.ofBytes(bytes).value();
      e.store.claim(s, op, digest, bytes.length, attempt, key, AuditActor.user(a.actorId()));
      Path file = Files.createTempFile(Path.of(args[1]).getParent(), "probe-", ".bin");
      Files.write(file, bytes);
      e.objects.put(key, file, bytes.length, digest);
      Files.delete(file);
      Files.writeString(Path.of(args[1]), op);
      Runtime.getRuntime().halt(17);
    }
  }
}
