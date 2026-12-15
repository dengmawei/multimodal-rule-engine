package io.gewu.platform.packages.validation;

import java.io.IOException;

/** Reuses the actual T03 package fixture; no alternate manifest or static checker. */
public final class T02PackageFixture {
  private T02PackageFixture() {}

  public static byte[] valid() throws IOException {
    return PackageFixtures.zip(PackageFixtures.valid());
  }
}
