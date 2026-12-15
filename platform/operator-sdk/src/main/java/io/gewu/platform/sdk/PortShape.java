package io.gewu.platform.sdk;

import io.gewu.platform.contracts.PortContract;
import java.util.*;

/** Frozen stable connection points. Ordering is presentation, never graph execution order. */
public record PortShape(List<PortContract> ports) {
  public PortShape {
    ports = List.copyOf(Objects.requireNonNull(ports));
    var identities = new HashSet<String>();
    for (var p : ports)
      if (!identities.add(p.portId()))
        throw new IllegalArgumentException("duplicate port identity");
    for (var p : ports)
      if (p.outputRule() == PortContract.OutputRule.INHERIT
          && ports.stream()
              .noneMatch(
                  i ->
                      i.direction() == PortContract.Direction.INPUT
                          && i.portId().equals(p.inheritedInputPort())))
        throw new IllegalArgumentException("inherited input port is absent");
  }

  public PortContract require(String portId) {
    return ports.stream()
        .filter(p -> p.portId().equals(portId))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("unknown port identity"));
  }
}
