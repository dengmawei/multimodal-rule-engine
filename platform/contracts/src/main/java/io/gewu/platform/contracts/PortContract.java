package io.gewu.platform.contracts;

import java.util.*;

/** Stable graph connection point; connection count is unrelated to per-event output cardinality. */
public record PortContract(
    String portId,
    Direction direction,
    String role,
    Cardinality connections,
    EventRequirement requirement,
    OutputRule outputRule,
    String inheritedInputPort) {
  public PortContract {
    Checks.token(portId, "portId");
    Objects.requireNonNull(direction);
    Checks.token(role, "port role");
    Objects.requireNonNull(connections);
    Objects.requireNonNull(requirement);
    Objects.requireNonNull(outputRule);
    if (direction == Direction.INPUT
        && (outputRule != OutputRule.NONE || inheritedInputPort != null))
      throw new IllegalArgumentException("input cannot declare output derivation");
    if (direction == Direction.OUTPUT && outputRule == OutputRule.NONE)
      throw new IllegalArgumentException("output derivation required");
    if (outputRule == OutputRule.INHERIT) {
      if (inheritedInputPort == null)
        throw new IllegalArgumentException("inherited input port required");
      Checks.token(inheritedInputPort, "inherited port");
    } else if (inheritedInputPort != null)
      throw new IllegalArgumentException("unexpected inherited input port");
  }

  public enum Direction {
    INPUT,
    OUTPUT
  }

  public enum OutputRule {
    NONE,
    FIXED,
    INHERIT,
    RESOLVED
  }

  public record Cardinality(int min, int max) {
    public Cardinality {
      if (min < 0 || max < min)
        throw new IllegalArgumentException("invalid connection cardinality");
    }
  }

  /** 声明单位后按契约中的单位代码精确匹配，缺省保持旧包的字段约束。 */
  public record FieldRequirement(String path, ValueType type, boolean nullable, String unit) {
    public FieldRequirement(String path, ValueType type, boolean nullable) {
      this(path, type, nullable, null);
    }

    public FieldRequirement {
      Checks.text(path, "field path");
      Objects.requireNonNull(type);
      if (type instanceof ValueType.NullableType)
        throw new IllegalArgumentException("field requirement uses explicit nullable flag");
      if (unit != null) Checks.text(unit, "unit");
    }
  }

  public record EventRequirement(
      Set<String> acceptedKinds,
      Set<EventContract.ChangeMode> acceptedChanges,
      EventContract.TimeDomain timeDomain,
      List<FieldRequirement> fields,
      Set<String> acceptedQuality,
      boolean completeChangesRequired,
      boolean acceptsDeletes) {
    public EventRequirement(
        Set<String> acceptedKinds,
        Set<EventContract.ChangeMode> acceptedChanges,
        EventContract.TimeDomain timeDomain,
        List<FieldRequirement> fields,
        Set<String> acceptedQuality,
        boolean completeChangesRequired) {
      this(
          acceptedKinds,
          acceptedChanges,
          timeDomain,
          fields,
          acceptedQuality,
          completeChangesRequired,
          false);
    }

    public EventRequirement {
      acceptedKinds = EventContract.names(acceptedKinds, "accepted kind");
      acceptedChanges = Set.copyOf(Objects.requireNonNull(acceptedChanges));
      if (acceptsDeletes && !acceptedChanges.contains(EventContract.ChangeMode.UPSERT))
        throw new IllegalArgumentException("delete acceptance requires upsert capability");
      if (acceptedKinds.isEmpty() || acceptedChanges.isEmpty())
        throw new IllegalArgumentException("explicit accepted kinds and changes required");
      Objects.requireNonNull(timeDomain);
      fields = List.copyOf(Objects.requireNonNull(fields));
      acceptedQuality = EventContract.names(acceptedQuality, "accepted quality");
    }
  }
}
