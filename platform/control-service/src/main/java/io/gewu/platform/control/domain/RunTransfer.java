package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.ProductionCalendar.View;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.json.PlanningFingerprint;
import io.gewu.platform.plan.OperatorPlanAdmission.Compiled;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.sdk.ResourceSnapshot;
import java.util.*;

/** 受管图的运行许可。运行、版本和固定会话各有独立身份，任何预加载材料都不产生写权。 */
public final class RunTransfer {
  private RunTransfer() {}

  public enum Operation { START, MOVE, SWITCH, ROLLBACK, REVOKE }
  public record Scope(Identity space, Identity rules, Identity run) {
    public Scope { List.of(space, rules, run); }
  }
  public record Slot(Identity stage, Identity partition) {
    public Slot { List.of(stage, partition); }
    public Partition at(Scope scope, Identity version) {
      return new Partition(scope.space(), scope.run(), version, stage, partition);
    }
  }

  /** 版本名不可复用。退回旧计划同样发布新版本，避免旧提交和旧查证串入新日志。 */
  public record Command(Scope scope, Identity request, long revision, Operation operation,
                        Identity version, PackageDigest fingerprint, IdentityProof target,
                        Slot move, Long switchMillis, boolean confirmed) {
    public Command {
      List.of(scope, request, operation);
      if (revision < 0 || (operation == Operation.MOVE) != (move != null)
          || (operation == Operation.SWITCH || operation == Operation.ROLLBACK) != (switchMillis != null))
        throw new IllegalArgumentException("INVALID_TRANSFER_COMMAND");
      if (operation != Operation.REVOKE) List.of(version, fingerprint, target);
      else if (version != null || fingerprint != null || target != null)
        throw new IllegalArgumentException("INVALID_REVOCATION");
    }
  }

  public record Branch(Identity node, PackageDigest resource, ProductionCalendar calendar, Set<View> views) {
    public Branch {
      List.of(node, resource, calendar);
      views = Set.copyOf(views);
      if (views.isEmpty()) throw new IllegalArgumentException("CALENDAR_VIEW_REQUIRED");
    }
  }

  public record Slice(Slot slot, List<BusinessKey> keys, long bytes, long timers) {
    public Slice { keys = List.copyOf(keys); }
  }

  /** 从服务端重新准入的计划展开全部分区，空分区也必须参与换版。 */
  public record Plan(Identity version, PackageDigest fingerprint, PackageDigest sdk,
                     CodecRef codec, PackageDigest stateContract, Map<String, PackageDigest> packages,
                     List<Slice> slices, List<Branch> calendars) {
    public Plan {
      List.of(version, fingerprint, sdk, codec, stateContract);
      packages = Map.copyOf(packages);
      slices = List.copyOf(slices);
      calendars = List.copyOf(calendars);
      if (packages.isEmpty() || slices.isEmpty()) throw new IllegalArgumentException("EMPTY_RUN_PLAN");
    }

    public static Plan freeze(Scope scope, Identity version, Compiled compiled, PackageDigest sdk,
                              CodecRef codec, List<Branch> branches) {
      require(scope.space().equals(compiled.space()) && scope.rules().equals(compiled.graph().rules()),
          "RUN_SCOPE_MISMATCH");
      var packages = new TreeMap<String, PackageDigest>();
      var calendars = new HashMap<Identity, PackageDigest>();
      var contract = new ArrayList<Object>();
      for (var spec : compiled.graph().nodes()) {
        var node = spec.resolved();
        packages.put(node.nodeId().value(), node.packageDigest());
        // 外层编码相同也不能混用不同的键编码、状态槽、时间域和处理次序。
        contract.add(List.of(node.nodeId(), node.operatorType(), node.requirements(), node.stateDescriptors()));
        for (var resource : spec.resourceSnapshots().values()) {
          if (resource.kind() == ResourceSnapshot.Kind.CALENDAR) {
            require(calendars.put(node.nodeId(), resource.contentDigest()) == null,
                "AMBIGUOUS_CALENDAR_NODE");
          }
        }
      }
      for (var branch : branches) {
        require(branch.resource().equals(calendars.remove(branch.node()))
            && scope.space().equals(branch.calendar().ref().spaceId()), "CALENDAR_BINDING_MISMATCH");
      }
      require(calendars.isEmpty(), "CALENDAR_BRANCH_MISSING");

      var domains = new HashMap<Identity, Identity>();
      for (var stage : compiled.partitions().request().stages())
        domains.put(stage.stageId(), stage.partition().keyDomain());

      var slices = new ArrayList<Slice>();
      for (var layout : compiled.partitions().selected().layouts()) {
        var groups = new ArrayList<List<BusinessKey>>();
        for (var ignored : layout.usage()) groups.add(new ArrayList<>());
        for (var assignment : layout.assignments())
          groups.get(assignment.partition()).add(new BusinessKey(domains.get(layout.stageId()), assignment.key()));
        for (int i = 0; i < groups.size(); i++) {
          var usage = layout.usage().get(i);
          slices.add(new Slice(new Slot(layout.stageId(), new Identity("p" + i)),
              groups.get(i), usage.stateBytes(), usage.timers()));
        }
      }
      for (var stage : compiled.graph().stages()) contract.add(List.of(stage.stageId(), stage.nodeIds()));
      return new Plan(version, compiled.fingerprint(), sdk, codec,
          PlanningFingerprint.of("run-state-contract-v1", contract), packages, slices, branches);
    }
  }

  /** 摘要由原包逐键解码核实，覆盖去重、时间进度、缓冲、定时载荷和状态。原件由宿主持有。 */
  public record Cell(BusinessKey key, PackageDigest content) {
    public Cell { List.of(key, content); }
  }
  public record Image(Boundary head, Map<String, Long> positions, CodecRef format,
                      PackageDigest checkpoint, PackageDigest inbox, PackageDigest delivery,
                      List<Cell> cells, List<Action> actions, Set<Identity> alarms,
                      Set<Identity> windows, boolean pendingDelivery, boolean pendingHandoff) {
    public Image {
      List.of(head, format, checkpoint, inbox, delivery);
      positions = Map.copyOf(positions);
      cells = List.copyOf(cells);
      actions = List.copyOf(actions);
      alarms = Set.copyOf(alarms);
      windows = Set.copyOf(windows);
      if (positions.values().stream().anyMatch(p -> p < 0))
        throw new IllegalArgumentException("INVALID_CHANNEL_POSITION");
    }
  }

  /** 由控制宿主停领并核实原批、检查点、交付及接管日志后提供。未决原批不能当作未提交。 */
  public record Cut(IdentityProof owner, Authority authority, Image image, Long stoppedAtMillis) {
    public Cut { List.of(owner, authority, image); }
  }

  public record Grant(Slot slot, IdentityProof worker, long epoch, Identity permit, Image origin) {
    public Grant { List.of(slot, worker, permit, origin); }

    /** 新许可只能从继承头接续。其后仍由日志核验完整前驱链，不能仅凭较大序号证明提交。 */
    public void requireFrontier(Boundary head, Map<String, Long> positions) {
      if (origin.head().commitSeq() == head.commitSeq()) {
        require(origin.head().equals(head) && origin.positions().equals(positions), "SOURCE_PREFIX_REGRESSED");
        return;
      }
      require(head.partition().equals(origin.head().partition())
          && head.commitSeq() > origin.head().commitSeq() && head.ownerEpoch() == epoch, "SOURCE_PREFIX_REGRESSED");
      origin.positions().forEach((channel, position) ->
          require(positions.getOrDefault(channel, -1L) >= position, "SOURCE_PREFIX_REGRESSED"));
    }
  }
  public record State(long revision, Plan plan, PackageDigest previous,
                      List<Grant> grants, boolean interrupted) {
    public State { grants = List.copyOf(grants); }
    public static State empty() { return new State(0, null, null, List.of(), false); }
  }

  /** 拒绝及撤权均不创建业务事件。撤权后保留原持有者和检查点引用，禁止发放任何计算或外发许可。 */
  public record Decision(Identity actor, Command command, String result, State state, List<Image> sources) {
    public Decision { sources = List.copyOf(sources); }
  }

  public static final class Refused extends IllegalStateException {
    public Refused(String reason) { super(reason); }
  }
  public static void require(boolean accepted, String reason) {
    if (!accepted) throw new Refused(reason);
  }
}
