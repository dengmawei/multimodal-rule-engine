package io.gewu.platform.packages.preview.application;

import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.packages.admission.AdmissionException;
import io.gewu.platform.packages.admission.domain.AuditActor;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.preview.domain.PreviewGrantStore.Open;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Private host key derives retry-stable, narrowly bound resource credentials. Store hashes only. */
public final class PreviewCredentials {
  private final byte[] key;
  public PreviewCredentials(byte[] key) {
    if (key == null || key.length != 32) throw new IllegalArgumentException("32-byte private resource key required");
    this.key = key.clone();
  }
  public String issue(Scope scope, AuditActor actor, Open request) {
    try {
      var bytes = new ByteArrayOutputStream();
      try (var out = new DataOutputStream(bytes)) {
        for (String field : new String[]{"wp01-preview-resource-v1", scope.tenantId(), scope.orgId(), scope.spaceId(),
            actor.actorId(), actor.serviceActor(), request.grantId(), request.requestId(), request.sessionId(),
            request.pageInstanceId(), request.digest()}) {
          byte[] value = field.getBytes(StandardCharsets.UTF_8);
          out.writeInt(value.length); out.write(value);
        }
        out.writeLong(request.catalogGeneration());
      }
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(bytes.toByteArray()));
    } catch (IOException | GeneralSecurityException unexpected) {
      throw new IllegalStateException("RESOURCE_CREDENTIAL_UNAVAILABLE", unexpected);
    }
  }
  public static String hash(String token) {
    if (token == null || !token.matches("[A-Za-z0-9_-]{43}"))
      throw new AdmissionException("RESOURCE_CREDENTIAL_INVALID", 403);
    return PackageDigest.ofBytes(token.getBytes(StandardCharsets.US_ASCII)).value();
  }
}
