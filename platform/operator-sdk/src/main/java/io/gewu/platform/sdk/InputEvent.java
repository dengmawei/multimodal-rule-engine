package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.Objects;

/** Business input on one resolved stable input port, not a runtime control message. */
public record InputEvent(String inputPortId, EventRecord event) {
  public InputEvent {
    new Identity(inputPortId);
    Objects.requireNonNull(event);
  }
}
