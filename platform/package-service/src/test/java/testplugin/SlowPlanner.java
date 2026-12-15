package testplugin;

/**
 * Trusted test fixture: bounded constructor work, no owned threads, connections or business calls.
 */
public final class SlowPlanner extends TrustedPlanner {
  public SlowPlanner() {
    try {
      Thread.sleep(2000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }
}
