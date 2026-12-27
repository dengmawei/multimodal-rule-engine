package io.gewu.platform.control.domain;

import static io.gewu.platform.control.domain.RunTransfer.*;
import static io.gewu.platform.control.domain.RunTransfer.Operation.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.Action;
import io.gewu.platform.contracts.RuntimeCommit.Boundary;
import io.gewu.platform.contracts.RuntimeCommit.BusinessKey;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import java.util.*;

/** 分区恢复证明来自目标独立回读。对比源端固定切点，不能以“进程已启动”代替恢复。 */
public final class TransferChecks {
  private TransferChecks() {}

  public record Reservation(IdentityProof session, PackageDigest fingerprint,
                            Map<String, PackageDigest> packages, int slots,
                            long stateBytes, long timers, long recoveryBytes) {
    public Reservation {
      List.of(session, fingerprint);
      packages = Map.copyOf(packages);
    }
  }

  public record Prepared(Plan plan, Reservation reservation, Map<Slot, Cut> sources,
                         Map<Slot, Image> restored, long restoreBytes) {
    public Prepared {
      List.of(plan, reservation);
      sources = Map.copyOf(sources);
      restored = Map.copyOf(restored);
    }
  }

  public static void command(State state, Command cmd) {
    require(cmd.revision() == state.revision(), "CONTROL_REVISION_CHANGED");
    require(!state.interrupted(), "RUN_INTERRUPTED");
    require((state.plan() == null) == (cmd.operation() == START), "INVALID_RUN_TRANSITION");
    if (cmd.operation() == REVOKE) return;

    require(cmd.confirmed(), "OPERATOR_CONFIRMATION_REQUIRED");
    if (cmd.operation() == ROLLBACK)
      require(cmd.fingerprint().equals(state.previous()), "ROLLBACK_PLAN_MISMATCH");
  }

  public static Decision decide(Identity actor, State state, Command cmd, Prepared prepared) {
    command(state, cmd);
    long revision = Math.incrementExact(state.revision());
    if (cmd.operation() == REVOKE) {
      var stopped = new State(revision, state.plan(), state.previous(), state.grants(), true);
      return new Decision(actor, cmd, "INTERRUPTED", stopped, List.of());
    }

    var plan = prepared.plan();
    boolean move = cmd.operation() == MOVE;
    require(plan.fingerprint().equals(cmd.fingerprint()) && plan.version().equals(cmd.version()),
        "PUBLISHED_PLAN_MISMATCH");
    if (move) require(plan.equals(state.plan()), "MOVE_CHANGES_PLAN");
    var selected = plan.slices().stream().filter(s -> !move || s.slot().equals(cmd.move())).toList();
    require(!selected.isEmpty(), "UNKNOWN_PARTITION");
    admission(cmd, prepared, selected);

    var sources = new ArrayList<Image>();
    var grants = new LinkedHashMap<Slot, Grant>();
    for (var grant : state.grants()) grants.put(grant.slot(), grant);
    if (state.plan() != null) {
      for (var slice : state.plan().slices()) {
        if (move && !slice.slot().equals(cmd.move())) continue;
        var cut = prepared.sources().get(slice.slot());
        source(cmd, state.plan(), slice, grants.get(slice.slot()), cut);
        sources.add(cut.image());
      }
      if (!move) {
        require(state.plan().codec().equals(plan.codec())
            && state.plan().stateContract().equals(plan.stateContract()), "INCOMPATIBLE_STATE_FORMAT");
        calendars(state.plan(), plan, cmd.switchMillis());
        grants.clear();
      }
    }
    require(sources.size() == prepared.sources().size(), "UNEXPECTED_SOURCE_PARTITION");

    // 以全组控制修订生成新代次。未参与局部搬移的分区继续使用原许可。
    var conversion = move || cmd.operation() == START ? Map.<Slot, PartitionSeed>of() : repartition(plan, sources);
    for (var slice : selected) {
      var image = prepared.restored().get(slice.slot());
      verifyImage(cmd.scope(), plan, slice, image);
      if (move) {
        require(image.equals(sources.get(0)), "PARTITION_RESTORE_MISMATCH");
      } else {
        require(image.head().commitSeq() == 0 && !image.pendingDelivery() && !image.pendingHandoff()
            && image.alarms().isEmpty() && image.windows().isEmpty(), "NEW_VERSION_NOT_CLEAN");
        if (cmd.operation() == START) require(image.actions().isEmpty(), "UNEXPECTED_INITIAL_ACTION");
        else conversion.get(slice.slot()).check(image);
      }
      grants.put(slice.slot(), new Grant(slice.slot(), cmd.target(), revision,
          new Identity("run-" + UUID.randomUUID()), image));
    }

    var previous = move || state.plan() == null ? state.previous() : state.plan().fingerprint();
    var after = new State(revision, plan, previous, List.copyOf(grants.values()), false);
    return new Decision(actor, cmd, cmd.operation().name(), after, sources);
  }

  private static void admission(Command cmd, Prepared prepared, List<Slice> slices) {
    var plan = prepared.plan();
    var reservation = prepared.reservation();
    require(cmd.target().equals(reservation.session())
        && plan.sdk().value().equals(cmd.target().sdkDigest()), "WORKER_SESSION_MISMATCH");
    require(plan.fingerprint().equals(reservation.fingerprint())
        && plan.packages().equals(reservation.packages()), "EXACT_PACKAGE_MISMATCH");

    long bytes = 0, timers = 0;
    for (var slice : slices) {
      bytes = Math.addExact(bytes, slice.bytes());
      timers = Math.addExact(timers, slice.timers());
    }
    require(reservation.slots() >= slices.size() && reservation.stateBytes() >= bytes
        && reservation.timers() >= timers && prepared.restoreBytes() >= 0
        && reservation.recoveryBytes() >= prepared.restoreBytes(), "RUN_CAPACITY_EXCEEDED");
    require(prepared.restored().size() == slices.size(), "INCOMPLETE_RESTORE_GROUP");
  }

  private static void source(Command cmd, Plan plan, Slice slice, Grant grant, Cut cut) {
    require(cut != null && grant != null && cut.owner().equals(grant.worker())
        && grant.epoch() == cut.authority().ownerEpoch()
        && grant.permit().equals(cut.authority().permitId()), "SOURCE_NOT_FENCED");
    var authority = cut.authority();
    require(authority.unresolved() == null, "QUERY_ORIGINAL_COMMIT");
    var image = cut.image();
    verifyImage(cmd.scope(), plan, slice, image);
    var origin = grant.origin();
    if (image.head().commitSeq() == origin.head().commitSeq()) {
      // 计算未推进时交付可以独立结算，但不能替换原计算内容或清空未恢复实例。
      require(image.head().equals(origin.head()) && image.cells().equals(origin.cells())
          && image.positions().equals(origin.positions()) && image.actions().equals(origin.actions())
          && image.alarms().equals(origin.alarms()) && image.windows().equals(origin.windows()),
          "SOURCE_PREFIX_REGRESSED");
    } else {
      require(image.head().commitSeq() > origin.head().commitSeq()
          && image.head().ownerEpoch() == grant.epoch(), "SOURCE_PREFIX_REGRESSED");
      origin.positions().forEach((channel, position) ->
          require(image.positions().getOrDefault(channel, -1L) >= position, "SOURCE_PREFIX_REGRESSED"));
    }
    require(authority.head().equals(image.head()) && authority.stateFormat().equals(image.format())
        && authority.nextPositions().size() == image.positions().size()
        && authority.nextPositions().entrySet().stream()
            .allMatch(e -> e.getValue().equals(image.positions().get(e.getKey().value()))),
        "CHECKPOINT_HEAD_MISMATCH");

    if (cmd.operation() == MOVE) {
      require(!grant.worker().equals(cmd.target()), "ALREADY_OWNER");
      return;
    }
    require(cmd.switchMillis().equals(cut.stoppedAtMillis()), "STOP_BOUNDARY_MISMATCH");
    require(image.alarms().isEmpty(), "OLD_VERSION_OWNS_ALARM");
    require(image.windows().isEmpty(), "OLD_VERSION_OWNS_WINDOW");
    require(!image.pendingDelivery() && !image.pendingHandoff(), "PREDECESSOR_OUTSTANDING");
  }

  private static void verifyImage(Scope scope, Plan plan, Slice slice, Image image) {
    require(image != null && slice.slot().at(scope, plan.version()).equals(image.head().partition()),
        "RESTORE_PARTITION_MISMATCH");
    require(plan.codec().equals(image.format()), "INCOMPATIBLE_STATE_FORMAT");
    var keys = Set.copyOf(slice.keys());
    var seen = new HashSet<BusinessKey>();
    for (var cell : image.cells())
      require(keys.contains(cell.key()) && seen.add(cell.key()), "PARTIAL_OR_FOREIGN_KEY");
    require(seen.equals(keys), "INCOMPLETE_PARTITION");
    var slots = new HashSet<List<?>>();
    for (var action : image.actions())
      require(keys.contains(action.key()) && slots.add(List.of(action.nodeId(), action.key(),
          action.slot(), action.domain())), "INVALID_ACTION_OWNER");
    require(image.actions().size() <= slice.timers(), "ACTION_BUDGET_EXCEEDED");
  }

  private static void calendars(Plan old, Plan next, long at) {
    var incoming = new HashMap<Identity, Branch>();
    for (var branch : next.calendars()) incoming.put(branch.node(), branch);
    for (var branch : old.calendars()) {
      var replacement = incoming.remove(branch.node());
      require(replacement != null, "CALENDAR_BRANCH_MISSING");
      var views = EnumSet.copyOf(branch.views());
      views.addAll(replacement.views());
      var conflicts = branch.calendar().crossing(replacement.calendar(), views, at);
      if (!conflicts.isEmpty()) throw new Refused("NO_COMMON_BOUNDARY/" + branch.node().value()
          + "/" + conflicts.get(0).view());
    }
    require(incoming.isEmpty(), "CALENDAR_BRANCH_MISSING");
  }

  /**
   * 停写后按新路由重组完整键集。按阶段和业务键核对独立回读的语义摘要，保留定时原身份。
   * 合并不同位置的同一通道缺少安全接续依据，禁止取最大位置跳过输入。
   */
  public static Map<Slot, PartitionSeed> repartition(Plan target, List<Image> sources) {
    record Address(Identity stage, BusinessKey key) {}
    var cells = new HashMap<Address, Cell>();
    var owners = new HashMap<Address, Image>();
    var actions = new HashMap<Address, List<Action>>();
    for (var image : sources) {
      var stage = image.head().partition().stageId();
      require(!image.cells().isEmpty() || image.positions().isEmpty(), "EMPTY_PARTITION_HAS_PROGRESS");
      for (var cell : image.cells()) {
        var address = new Address(stage, cell.key());
        require(cells.put(address, cell) == null, "DUPLICATE_SOURCE_KEY");
        owners.put(address, image);
      }
      for (var action : image.actions()) {
        var address = new Address(stage, action.key());
        require(owners.get(address) == image, "INVALID_ACTION_OWNER");
        actions.computeIfAbsent(address, ignored -> new ArrayList<>()).add(action);
      }
    }

    var result = new LinkedHashMap<Slot, PartitionSeed>();
    for (var slice : target.slices()) {
      var positions = new TreeMap<String, Long>();
      var originals = new LinkedHashMap<Boundary, PackageDigest>();
      var assigned = new ArrayList<Cell>();
      var timers = new ArrayList<Action>();
      for (var key : slice.keys()) {
        var address = new Address(slice.slot().stage(), key);
        var cell = cells.remove(address);
        require(cell != null, "CONVERTED_STATE_MISMATCH");
        assigned.add(cell);
        timers.addAll(actions.getOrDefault(address, List.of()));
        var owner = owners.get(address);
        if (originals.putIfAbsent(owner.head(), owner.checkpoint()) != null) continue;
        owner.positions().forEach((channel, position) -> {
          var previous = positions.putIfAbsent(channel, position);
          require(previous == null || previous.equals(position), "INPUT_FRONTIER_CONFLICT");
        });
      }
      result.put(slice.slot(), new PartitionSeed(originals, positions, assigned, timers));
    }
    require(cells.isEmpty(), "CONVERSION_INCOMPLETE");
    return Map.copyOf(result);
  }

  /** 只给出原件清单和按新路由分配的键，供目标被动装载。换权时独立重算并比对目标回读。 */
  public record PartitionSeed(Map<Boundary, PackageDigest> originals, Map<String, Long> positions,
                              List<Cell> cells, List<Action> actions) {
    public PartitionSeed {
      originals = Map.copyOf(originals);
      positions = Map.copyOf(positions);
      cells = List.copyOf(cells);
      actions = List.copyOf(actions);
    }

    void check(Image image) {
      require(Set.copyOf(cells).equals(Set.copyOf(image.cells())), "CONVERTED_STATE_MISMATCH");
      require(positions.equals(image.positions()), "CONVERTED_PROGRESS_MISMATCH");
      require(Set.copyOf(actions).equals(Set.copyOf(image.actions())), "CONVERTED_TIMER_MISMATCH");
    }
  }
}
