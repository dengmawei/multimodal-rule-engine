package io.gewu.platform.plan;

import io.gewu.platform.contracts.*;
import io.gewu.platform.sdk.ResourceSnapshot;
import io.gewu.platform.contracts.PublicValue.*;
import io.gewu.platform.plan.SamplingChannel.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 及时均温的有效时间独立于事件时间进度。原件留在宿主，查询只给出受权前缀的摘要。 */
public final class SamplingValidity {
  private SamplingValidity() {}

  public record Profile(String source, String snapshot, String relation, String group, String stage,
                        Set<String> members, long age) {
    public Profile { members = Set.copyOf(members); }
  }

  /** 双端从已冻结计划和快照取年龄、名册和真实来源。清单关联键本身不授予任何读写权。 */
  public static Profile profile(ExecutionPlan plan, MultiRoleSnapshot snapshot, Storage storage) {
    var nodes = new HashMap<String, ExecutionPlan.NodeSpec>();
    for (var node : plan.nodes()) require(nodes.put(node.resolved().operatorType(), node) == null);
    require(storage.validitySourceKey() != null && storage.planFingerprint().equals(plan.planFingerprint().value())
        && nodes.keySet().equals(Set.of("asset.input", "relation.group", "collection.statistics", "gewu.result.publish"))
        && snapshot.content().streams().size() == 1 && snapshot.ref().spaceId().value().equals(storage.spaceId()));
    require(snapshot.content().streams().iterator().next().ref().sourceInstanceId().value()
        .startsWith("kafka." + storage.clusterId() + "."));
    var join = nodes.get("relation.group");
    var stats = nodes.get("collection.statistics");
    var config = join.resolved().canonicalConfig().value().values();
    var metrics = stats.resolved().canonicalConfig().value().values();
    var sink = nodes.get("gewu.result.publish").resolved().canonicalConfig().value().values();
    require(new TextValue("INPUT").equals(config.get("kind")) && new TextValue("temp").equals(config.get("port"))
        && new TextValue("temp").equals(metrics.get("field"))
        && new TextValue("HTTP").equals(sink.get("kind"))
        && new TextValue("EVERY_RESULT").equals(sink.get("publish"))
        && new TextValue(stats.resolved().nodeId().value()).equals(sink.get("sourceNode"))
        && sink.get("fields") instanceof ListValue fields && fields.values().size() == 1
        && fields.values().get(0) instanceof ObjectValue field
        && new TextValue("mean").equals(field.values().get("source"))
        && config.get("relation") instanceof TextValue && config.get("relation").equals(metrics.get("relation"))
        && metrics.get("metrics") instanceof ListValue list && list.values().stream().anyMatch(value ->
            value instanceof ObjectValue row && new TextValue("MEAN").equals(row.values().get("method"))
                && new TextValue("mean").equals(row.values().get("id"))));
    var age = config.get("ageMs");
    long millis = age instanceof DecimalValue d ? d.value().longValueExact()
        : age instanceof Int32Value i ? i.value() : age instanceof Int64Value l ? l.value() : -1;
    var key = new Identity(((TextValue) config.get("relation")).value());
    var relation = join.resourceSnapshots().get(key);
    require(millis == storage.validMillis() && relation != null && relation.kind() == ResourceSnapshot.Kind.RELATION
        && relation.equals(stats.resourceSnapshots().get(key)) && relation.permittedActions().contains("readMembers"));
    var roster = relation.description().values();
    var members = new TreeSet<String>();
    snapshot.content().members().keySet().forEach(id -> members.add(id.value()));
    var group = snapshot.ref().groupId().value();
    var binding = snapshot.ref().contentDigest().value();
    require(!members.isEmpty() && roster.get("members") instanceof ObjectValue rows
        && rows.values().keySet().equals(members) && new TextValue(group).equals(roster.get("group"))
        && new TextValue(binding).equals(roster.get("bindingDigest")));
    var stage = plan.stages().stream().filter(s -> s.nodeIds().equals(List.of(join.resolved().nodeId())))
        .findFirst().orElseThrow();
    return new Profile(snapshot.content().streams().iterator().next().ref().sourceInstanceId().value(), binding,
        relation.contentDigest().value(), group, stage.stageId().value(), members, millis);
  }

  public record Clock(String clockId, String runId, String sourceKey, long throughMs,
                      long validMillis, String proofSha256) {}
  public record Progress(String request, long generation, String snapshot, String source, int partition,
                         long nextOffset, long ingressSeq, String ingressDigest, String stage, long stageSeq,
                         String stageDigest, int expected, int valid, Long nextDueMs, long sequence,
                         String digest, long wakeMs, long submitMs, long confirmedMs, long expiries) {}
  public record Expiry(long sequence, long dueMs, long wakeMs, String state) {}
  public record Report(Clock validity, Progress progress, Expiry lastExpiry) {}

  public static Report report(Start start, long through, Progress progress, Expiry expiry) {
    var storage = start.storage();
    String id = start.originDigest().value().substring(7);
    var proof = PackageDigest.ofBytes(WorkerPreparationCodec.write(Arrays.asList(
        "sampling-validity-v1", id, through, progress, expiry)).getBytes(UTF_8));
    return new Report(new Clock(id, storage.runId(), storage.validitySourceKey(), through,
        storage.validMillis(), proof.value().substring(7)), progress, expiry);
  }

  public static void verify(Start start, Profile profile, Resident view, Report report) {
    var p = report.progress();
    var expiry = report.lastExpiry();
    long through = report.validity().throughMs();
    require(report.equals(report(start, through, p, expiry)) && p.request().equals(start.digest().value())
        && p.generation() == view.generation() && p.snapshot().equals(profile.snapshot())
        && p.source().equals(profile.source()) && p.partition() == start.storage().sourcePartition()
        && p.nextOffset() >= start.segment().from() && p.nextOffset() <= view.nextOffset()
        && p.sequence() > p.ingressSeq() && p.ingressSeq() >= 0 && p.stageSeq() == p.ingressSeq()
        && (p.ingressSeq() == 0) == (p.nextOffset() == start.storage().startOffset())
        && (p.ingressSeq() > 0 || p.valid() == 0 && p.expiries() == 0)
        && p.stage().equals(profile.stage()) && p.expected() == profile.members().size()
        && p.valid() >= 0 && p.valid() <= p.expected() && (p.valid() == 0) == (p.nextDueMs() == null)
        && (p.nextDueMs() == null || p.nextDueMs() > through)
        && through > 0 && through == p.wakeMs() - 1 && p.wakeMs() <= p.submitMs()
        && p.submitMs() <= p.confirmedMs() && p.confirmedMs() <= view.observed()
        && p.expiries() >= 0 && p.expiries() <= p.ingressSeq() && (p.expiries() == 0) == (expiry == null)
        && (expiry == null || "UNKNOWN".equals(expiry.state()) && expiry.dueMs() <= through
            && expiry.dueMs() > 0 && expiry.wakeMs() >= expiry.dueMs() && expiry.wakeMs() <= p.wakeMs()
            && expiry.sequence() > 0 && expiry.sequence() <= p.sequence())
        && view.stages().stream().anyMatch(s -> s.head().partition().stageId().value().equals(p.stage())
            && (s.head().commitSeq() > p.stageSeq() || s.head().commitSeq() == p.stageSeq()
                && s.head().frameDigest().value().equals(p.stageDigest()))));
    List.of(new PackageDigest(p.digest()), new PackageDigest(p.ingressDigest()), new PackageDigest(p.stageDigest()));
  }

  private static void require(boolean ok) {
    if (!ok) throw new IllegalArgumentException("INVALID_VALIDITY_PROOF");
  }
}
