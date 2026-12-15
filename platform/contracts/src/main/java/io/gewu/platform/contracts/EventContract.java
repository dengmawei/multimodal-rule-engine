package io.gewu.platform.contracts;

import java.util.*;

/** Declares fields and business semantics; it contains no runtime values or platform grants. */
public record EventContract(
    Identity contractId,
    Set<String> recordKinds,
    Map<String, Field> fields,
    KeySemantics keySemantics,
    TimeSemantics timeSemantics,
    ChangeSemantics changeSemantics,
    Set<String> qualityCodes,
    Map<String, Map<String, Field>> recordKindFields) {
  public EventContract(Identity contractId, Set<String> recordKinds, Map<String, Field> fields,
      KeySemantics keySemantics, TimeSemantics timeSemantics, ChangeSemantics changeSemantics, Set<String> qualityCodes) {
    this(contractId, recordKinds, fields, keySemantics, timeSemantics, changeSemantics, qualityCodes, null);
  }

  public EventContract {
    Objects.requireNonNull(contractId);
    recordKinds = names(recordKinds, "record kind");
    if (recordKinds.isEmpty()) throw new IllegalArgumentException("record kinds required");
    fields = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(fields)));
    fields.forEach(
        (k, v) -> {
          Checks.text(k, "field path");
          Objects.requireNonNull(v);
        });
    Objects.requireNonNull(keySemantics);
    Objects.requireNonNull(timeSemantics);
    Objects.requireNonNull(changeSemantics);
    qualityCodes = names(qualityCodes, "quality code");
    if (recordKindFields != null) {
      if (recordKinds.size() < 2 || !recordKindFields.keySet().equals(recordKinds)) {
        throw new IllegalArgumentException("record branches must explicitly cover every declared kind");
      }
      var knownFields = fields.keySet();
      var branches = new LinkedHashMap<String, Map<String, Field>>();
      recordKindFields.forEach((kind, input) -> {
        var branch = Map.copyOf(input);
        branch.keySet().forEach(name -> {
          Checks.text(name, "branch field path");
          if (knownFields.contains(name)) throw new IllegalArgumentException("branch duplicates a common field");
        });
        branches.put(kind, branch);
      });
      recordKindFields = Map.copyOf(branches);
    }
  }

  /** 非联合契约沿用原公共字段，联合契约按可靠信封的 recordKind 选取一条分支。 */
  public Map<String, Field> fieldsFor(String recordKind) {
    if (!recordKinds.contains(recordKind)) throw new IllegalArgumentException("record kind outside event contract");
    if (recordKindFields == null) return fields;

    var selected = new LinkedHashMap<>(fields);
    selected.putAll(recordKindFields.get(recordKind));
    return Map.copyOf(selected);
  }

  static Set<String> names(Set<String> values, String name) {
    var result = Set.copyOf(Objects.requireNonNull(values));
    result.forEach(v -> Checks.token(v, name));
    return result;
  }

  public enum ChangeMode {
    APPEND,
    UPSERT,
    RETRACT
  }

  public enum TimeDomain {
    EVENT_TIME,
    PROCESSING_TIME,
    NONE
  }

  public record Field(ValueType type, boolean required, String unit, String meaning) {
    public Field {
      Objects.requireNonNull(type);
      if (unit != null) Checks.text(unit, "unit");
      if (meaning != null) Checks.text(meaning, "meaning");
    }
  }

  public record KeySemantics(String kind, List<String> fields, Identity encoding) {
    public KeySemantics {
      Checks.token(kind, "entity kind");
      fields = List.copyOf(Objects.requireNonNull(fields));
      if (fields.isEmpty() || new HashSet<>(fields).size() != fields.size())
        throw new IllegalArgumentException("distinct key fields required");
      fields.forEach(f -> Checks.text(f, "key field"));
      Objects.requireNonNull(encoding);
    }
  }

  /**
   * Quantum is declared in nanoseconds; business time fields never replace eventTime implicitly.
   */
  public record TimeSemantics(
      TimeDomain domain, String field, long quantumNanos, Map<String, String> businessTimeFields) {
    public TimeSemantics {
      Objects.requireNonNull(domain);
      if (domain != TimeDomain.NONE && field == null)
        throw new IllegalArgumentException("time field required");
      if (field != null) Checks.text(field, "time field");
      if (quantumNanos <= 0)
        throw new IllegalArgumentException("positive exact time quantum required");
      businessTimeFields = Map.copyOf(Objects.requireNonNull(businessTimeFields));
      businessTimeFields.forEach(
          (k, v) -> {
            Checks.token(k, "business time role");
            Checks.text(v, "business time path");
          });
    }
  }

  public record ChangeSemantics(
      Set<ChangeMode> modes,
      List<String> resultKeyFields,
      boolean completeChanges,
      boolean deletesAllowed) {
    public ChangeSemantics(
        Set<ChangeMode> modes, List<String> resultKeyFields, boolean completeChanges) {
      this(modes, resultKeyFields, completeChanges, false);
    }

    public ChangeSemantics {
      modes = Set.copyOf(Objects.requireNonNull(modes));
      if (modes.isEmpty()) throw new IllegalArgumentException("change modes required");
      if (deletesAllowed && !modes.contains(ChangeMode.UPSERT))
        throw new IllegalArgumentException("tombstones require explicit upsert support");
      resultKeyFields = List.copyOf(Objects.requireNonNull(resultKeyFields));
      resultKeyFields.forEach(f -> Checks.text(f, "result key field"));
      if ((modes.contains(ChangeMode.UPSERT) || modes.contains(ChangeMode.RETRACT))
          && resultKeyFields.isEmpty())
        throw new IllegalArgumentException("updates require result identity");
    }
  }
}
