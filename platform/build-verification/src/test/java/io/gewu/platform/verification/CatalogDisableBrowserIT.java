package io.gewu.platform.verification;
import org.junit.jupiter.api.*;

/** Adds actual catalog mutation and old-page restrictions to the unchanged B2 setup. */
class CatalogDisableBrowserIT {
  @Test @Timeout(240) void disableIsDurableAndExistingBrowserPageBecomesReadOnly() throws Exception {
    new PreviewBrowserIT().run(true);
  }
}
