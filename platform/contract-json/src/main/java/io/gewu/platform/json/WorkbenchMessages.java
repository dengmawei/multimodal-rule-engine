package io.gewu.platform.json;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.Revision;
import java.math.BigInteger;
import java.util.*;

/** 工作台读写的不可变值。空间来自已授权路径，引用不携带凭据或可重放的授权。 */
public final class WorkbenchMessages {
  private WorkbenchMessages() {}

  static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("inconsistent workbench fields");
  }

  static void ids(String... values) {
    for (String value : values) new Identity(value);
  }

  static void text(String value) {
    require(value != null && !value.isBlank());
  }

  public record GraphRef(String spaceId, String graphId, String graphRevision) {
    public GraphRef {
      ids(spaceId, graphId);
      new Revision(graphRevision);
    }
  }

  public enum Origin { ASSET_INHERITED, RULE_SPECIFIED }

  public record Resource(String spaceId, String resourceId, String publishedVersion, Origin origin) {
    public Resource {
      ids(spaceId, resourceId, publishedVersion);
      require(origin != null);
    }
  }

  public record Port(String nodeId, String portId) {
    public Port { ids(nodeId, portId); }
  }

  public record Input(String deviceId, String businessPointId, String fieldPath, String type,
                      String unit, Port from, Port to) {
    public Input {
      ids(deviceId, businessPointId, type);
      require(fieldPath.startsWith("/") && from != null && to != null);
      text(unit);
    }
  }

  /** 两种编辑视图共用一份配置及本地序号。布局保持为 JSON 文本，避免改动未知编辑器字段。 */
  public record Draft(GraphRef graph, long editSequence, String title, String objectId,
                      Resource asset, Resource calendar, List<Input> inputs, Port output,
                      List<Port> downstream, String method, long windowMillis, long validityMillis,
                      int minimumCoveragePercent, int minimumMembers, String editorStateJson) {
    public Draft {
      text(title);
      ids(objectId, method);
      require(editSequence >= 0 && asset.spaceId().equals(graph.spaceId()));
      if (calendar != null) {
        require(calendar.spaceId().equals(graph.spaceId()));
        // 日历引用精确匹配资产侧发布修订。其他资产的版本标识仍按原协议读取。
        new Revision(calendar.publishedVersion());
      }

      inputs = List.copyOf(inputs);
      downstream = List.copyOf(downstream);
      require(!inputs.isEmpty() && !downstream.isEmpty() && output != null
          && inputs.stream().allMatch(i -> i.to().nodeId().equals(output.nodeId()))
          && inputs.stream().map(Input::from).distinct().count() == inputs.size()
          && inputs.stream().map(Input::to).distinct().count() == inputs.size());
      require(windowMillis > 0 && validityMillis > 0 && minimumCoveragePercent > 0
          && minimumCoveragePercent <= 100 && minimumMembers > 0
          && minimumMembers <= inputs.stream().map(Input::deviceId).distinct().count());
      new ConfigurationJsonCodec().canonicalize(editorStateJson);
    }
  }

  public enum Action { SAVE, TRIAL, PUBLISH, START }

  public record RequestRef(Action action, GraphRef base, String requestId) {
    public RequestRef {
      require(action != null && base != null);
      ids(requestId);
    }
  }

  public sealed interface Command permits Save, Trial, Publish, Start {
    RequestRef request();
  }

  public enum Disposition { NEW_REQUEST, LOOKUP_ORIGINAL, REQUEST_CONFLICT, GRAPH_REVISION_CONFLICT }

  /**
   * 在相同租户、空间、调用者和命令种类下按原请求号找到已接纳的内容后比较。
   * 即使草稿已推进，原请求仍只查原结果。这里只表达协议，不负责授权、原子接纳或写入。
   */
  public static Disposition compare(Command submitted, Command original, GraphRef current) {
    var request = submitted.request();
    if (original != null) {
      var previous = original.request();
      require(previous.action() == request.action() && previous.requestId().equals(request.requestId())
          && previous.base().spaceId().equals(request.base().spaceId()));
      return original.equals(submitted) ? Disposition.LOOKUP_ORIGINAL : Disposition.REQUEST_CONFLICT;
    }

    return request.base().equals(current) ? Disposition.NEW_REQUEST : Disposition.GRAPH_REVISION_CONFLICT;
  }

  public record Save(RequestRef request, Draft draft) implements Command {
    public Save {
      require(request.action() == Action.SAVE && request.base().equals(draft.graph()));
    }
  }

  public record Preview(String previewId, Draft draft) {
    public Preview { ids(previewId); require(draft != null); }
  }

  public record PlanRef(GraphRef graph, String planFingerprint, String packageDigest,
                        String resourceSnapshotId) {
    public PlanRef {
      require(graph != null);
      new PackageDigest(planFingerprint);
      new PackageDigest(packageDigest);
      ids(resourceSnapshotId);
    }
  }

  public record Plan(String previewId, long editSequence, PlanRef plan, String scope,
                     List<String> requiredCapabilities, String explanation) {
    public Plan {
      ids(previewId, scope);
      require(editSequence >= 0 && plan != null);
      requiredCapabilities = List.copyOf(requiredCapabilities);
      require(!requiredCapabilities.isEmpty());
      requiredCapabilities.forEach(WorkbenchMessages::text);
      text(explanation);
    }
  }

  public record Trial(RequestRef request, PlanRef plan, String sampleVersion, String clockScriptId,
                      String expectationId, String outputMode) implements Command {
    public Trial {
      require(request.action() == Action.TRIAL && request.base().equals(plan.graph()));
      ids(sampleVersion, clockScriptId, expectationId);
      require("ISOLATED".equals(outputMode));
    }
  }

  public record Report(Trial trial, String reportId, String actualOutputId, boolean passed) {
    public Report {
      require(trial != null);
      ids(reportId, actualOutputId);
    }
  }

  public enum Change { FIRST_RELEASE, FORMULA, INPUT_SCOPE, TIME_POLICY, ALARM_STATE, METER_STATE,
                       LAYOUT, DESCRIPTION, TARGET }
  public enum Decision { RETRIAL, KEEP, REUSE }

  public record TargetReview(String bindingRevision, boolean mappingValid, boolean writeAllowed,
                             boolean pathChecked, boolean capable) {
    public TargetReview { new Revision(bindingRevision); }
  }

  /** 服务端针对候选计划和旧证据的决定。前端不能据已有报告推断复用，更不能凭复核跳过启动授权。 */
  public record Review(PlanRef candidate, String previousReportId, List<Change> changes,
                       TargetReview target, Decision decision, String reason) {
    public Review {
      changes = List.copyOf(changes);
      require(candidate != null && decision != null && !changes.isEmpty()
          && new HashSet<>(changes).size() == changes.size());
      text(reason);
      if (previousReportId != null) ids(previousReportId);
      require((target != null) == changes.contains(Change.TARGET));

      boolean presentation = changes.stream().allMatch(c -> c == Change.LAYOUT || c == Change.DESCRIPTION);
      if (presentation && previousReportId != null) {
        require(decision == Decision.KEEP);
      } else if (decision != Decision.RETRIAL) {
        require(decision == Decision.REUSE && previousReportId != null
            && changes.equals(List.of(Change.TARGET)) && target.mappingValid()
            && target.writeAllowed() && target.pathChecked() && target.capable());
      }
    }
  }

  public record Publish(RequestRef request, PlanRef plan, String reportId,
                        String controlRevision) implements Command {
    public Publish {
      require(request.action() == Action.PUBLISH && request.base().equals(plan.graph()));
      ids(reportId);
      new Revision(controlRevision);
    }
  }

  public record Start(RequestRef request, String publishedId, String controlRevision) implements Command {
    public Start {
      require(request.action() == Action.START);
      ids(publishedId);
      new Revision(controlRevision);
    }
  }

  public enum Phase { SUCCEEDED, UNKNOWN }
  public enum Next { NONE, LOOKUP }

  /** 未知不携带已生效身份。发布只冻结版本，启动才有正式运行身份。 */
  public record Receipt(RequestRef request, Phase phase, String resultRevision, String publishedId,
                        String runId, Next next) {
    public Receipt {
      require(request != null && phase != null);
      boolean success = phase == Phase.SUCCEEDED;
      require(!success || request.action() != Action.TRIAL);
      require(next == (success ? Next.NONE : Next.LOOKUP));
      require((resultRevision != null) == (success && request.action() == Action.SAVE));
      require((publishedId != null) == (success && request.action() == Action.PUBLISH));
      require((runId != null) == (success && request.action() == Action.START));
      if (publishedId != null) ids(publishedId);
      if (runId != null) ids(runId);
      if (resultRevision != null)
        require(resultRevision.equals(new BigInteger(request.base().graphRevision()).add(BigInteger.ONE).toString()));
    }
  }

  public enum Code {
    POINT_MISSING("SELECT_POINT"),
    GRAPH_REVISION_CONFLICT("COMPARE_REVISION"),
    TRUSTED_PROGRESS_REQUIRED("REVIEW_SOURCE"),
    CALENDAR_VERSION_MISSING("SELECT_CALENDAR"),
    REQUEST_CONFLICT("LOOKUP"),
    TARGET_UNKNOWN("LOOKUP_ATTEMPT"),
    ACCESS_DENIED("REQUEST_ACCESS");

    private final String action;

    Code(String action) {
      this.action = action;
    }
  }

  public record Location(Port port, String fieldPath) {
    public Location { require(port != null && fieldPath.startsWith("/")); }
  }

  public record Problem(Code code, String message, Location location, String action, String lookupRef) {
    public Problem {
      text(message);
      require(code != null && code.action.equals(action));
      if (code == Code.ACCESS_DENIED) {
        // 拒绝体只允许固定文案，不能通过引用、动作或动态错误串泄漏受限对象。
        require("无权访问，请重新申请权限。".equals(message) && location == null && lookupRef == null);
      } else {
        require(location != null);
        ids(lookupRef);
      }
    }
  }

  public record Context(GraphRef graph, String runId, String objectId, String sourceId, String nodeId,
                        String eventId, long startMillis, long endMillis, long observedAtMillis) {
    public Context {
      require(graph != null && startMillis < endMillis && observedAtMillis >= startMillis);
      ids(runId, objectId, sourceId, nodeId, eventId);
    }
  }

  public record Home(Context context, String impact, String action) {
    public Home {
      require(context != null && "OPEN_NODE".equals(action));
      text(impact);
    }
  }
}
