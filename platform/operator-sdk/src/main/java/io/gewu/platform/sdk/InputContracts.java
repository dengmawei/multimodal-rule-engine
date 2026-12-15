package io.gewu.platform.sdk;

import io.gewu.platform.contracts.*;
import java.util.*;

/** Actual incoming edge contracts, grouped by destination port without collapsing their sources. */
public record InputContracts(Map<String, List<Binding>> byPort) {
  public InputContracts {
    Objects.requireNonNull(byPort);
    var copy = new LinkedHashMap<String, List<Binding>>();
    var edges = new HashSet<Identity>();
    byPort.forEach(
        (port, bindings) -> {
          new Identity(port);
          var values = List.copyOf(Objects.requireNonNull(bindings));
          for (var b : values)
            if (!edges.add(b.edgeId()))
              throw new IllegalArgumentException("edge cannot be bound more than once");
          copy.put(port, values);
        });
    byPort = Collections.unmodifiableMap(copy);
  }

  public record Binding(
      Identity edgeId, Identity upstreamNodeId, String upstreamPortId, EventContract contract) {
    public Binding {
      Objects.requireNonNull(edgeId);
      Objects.requireNonNull(upstreamNodeId);
      new Identity(upstreamPortId);
      Objects.requireNonNull(contract);
    }
  }
}
