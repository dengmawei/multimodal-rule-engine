package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/**
 * Frozen public resource description. Credential references are names, never secrets or handles.
 */
public record ResourceSnapshot(
    Identity resourceId,
    Kind kind,
    PackageDigest contentDigest,
    PublicValue.ObjectValue description,
    Set<String> permittedActions) {
  public ResourceSnapshot {
    Objects.requireNonNull(resourceId);
    Objects.requireNonNull(kind);
    Objects.requireNonNull(contentDigest);
    Objects.requireNonNull(description);
    permittedActions = Set.copyOf(permittedActions);
    permittedActions.forEach(Identity::new);
  }

  public enum Kind {
    FIELD_DICTIONARY,
    UNIT_DICTIONARY,
    RELATION,
    CALENDAR,
    EXTERNAL_RESOURCE
  }
}
