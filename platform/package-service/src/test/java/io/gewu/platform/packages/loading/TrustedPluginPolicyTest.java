package io.gewu.platform.packages.loading;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.contracts.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class TrustedPluginPolicyTest {
  static final PackageDigest DIGEST = PackageDigest.ofBytes(new byte[] {1});

  @Test
  void permissionIsExactScopeAndDigestNotUploaderOrName() throws Exception {
    var policy = parse("space-a " + DIGEST.value() + "\n");
    assertTrue(policy.permits(new Identity("space-a"), DIGEST));
    assertFalse(policy.permits(new Identity("space-b"), DIGEST));
    assertFalse(policy.permits(new Identity("space-a"), PackageDigest.ofBytes(new byte[] {2})));
    assertFalse(parse("").permits(new Identity("space-a"), DIGEST));
  }

  @Test
  void malformedOrWildcardPolicyIsRejectedRatherThanPartiallyApplied() {
    for (String text :
        List.of(
            "* " + DIGEST.value(),
            "space-a *",
            "space-a " + DIGEST.value() + " extra",
            "space-a " + DIGEST.value() + "\nBROKEN",
            "space-a " + DIGEST.value() + "\nspace-a " + DIGEST.value()))
      assertThrows(IOException.class, () -> parse(text));
  }

  @Test
  void policyReadIsBoundedAndCallerOwnsStream() throws Exception {
    var closed = new java.util.concurrent.atomic.AtomicBoolean();
    var stream =
        new ByteArrayInputStream(new byte[65537]) {
          @Override
          public void close() {
            closed.set(true);
          }
        };
    assertThrows(IOException.class, () -> TrustedPluginPolicy.read(stream));
    assertFalse(closed.get());
  }

  static TrustedPluginPolicy parse(String text) throws IOException {
    return TrustedPluginPolicy.read(
        new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
  }
}
