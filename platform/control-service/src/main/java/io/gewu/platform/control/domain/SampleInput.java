package io.gewu.platform.control.domain;

import io.gewu.platform.contracts.*;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.json.AppendEventJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.SampleState;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 单运行有限输入清单。序号表示来源位置，接管与计算进度由运行时另外确认。 */
public final class SampleInput {
  private SampleInput() {}

  public static final int MAX_BYTES = 524_288;
  public static final int MAX_RECORDS = 256;
  private static final AppendEventJsonCodec CODEC = new AppendEventJsonCodec();

  public record Candidate(String manifestId,String sourceNodeId,String sourcePortId,List<EventRecord> records) {
    public Candidate {
      for (String id : List.of(manifestId,sourceNodeId,sourcePortId)) new Identity(id);
      records = List.copyOf(records);
      if (records.isEmpty() || records.size()>MAX_RECORDS
          || records.stream().map(EventRecord::eventId).distinct().count()!=records.size())
        throw new IllegalArgumentException("INVALID_SAMPLE_POSITIONS");
    }
  }

  public record Source(String operationId,String runId,String runScope,String runSpecFingerprint,String unitId,
      String connectorProfile,String connectorDigest,String manifestId,String sourceNodeId,String sourcePortId,
      int recordCount,String manifestDigest) {}

  public record Position(int sourcePosition,String eventId,String eventDigest) {}

  public record StoredRecord(int sourcePosition,String eventId,String eventDigest,String eventPayload) {
    Position position() { return new Position(sourcePosition,eventId,eventDigest); }
  }

  public record Receipt(Source source,List<Position> positions,String state) {
    public Receipt { positions = List.copyOf(positions); }
  }

  public record Manifest(Source source,List<StoredRecord> records) {
    public Manifest { records = List.copyOf(records); }

    public Receipt receipt() {
      // 查回原收据时复核全部受限内容，缺失或破坏的材料不能充当接管依据。
      if (source.recordCount()!=records.size() || records.isEmpty() || !source.manifestDigest().equals(digest(source,records)))
        throw new IllegalStateException("SAMPLE_MANIFEST_INTEGRITY_CHECK_FAILED");
      for (int index = 0; index < records.size(); index++) {
        var record = records.get(index);
        if (record.sourcePosition()!=index+1 || !record.eventDigest().equals(hash(record.eventPayload())))
          throw new IllegalStateException("SAMPLE_RECORD_INTEGRITY_CHECK_FAILED");
      }
      return new Receipt(source,records.stream().map(StoredRecord::position).toList(),"STAGED");
    }
  }

  public static Manifest bind(Row run, InitialRunAuthority.Snapshot authority, ExecutionPlan plan, Candidate candidate) {
    var node = plan.nodes().stream().filter(item -> item.role()==ExecutionPlan.Role.SOURCE
        && candidate.sourceNodeId().equals(item.resolved().nodeId().value())).findFirst()
        .orElseThrow(SampleInput::invalidSource);
    var contract = node.resolved().outputContracts().get(candidate.sourcePortId());
    if (contract==null) throw invalidSource();
    var stage = plan.stages().stream().filter(item -> item.role()==ExecutionPlan.Role.SOURCE
        && item.nodeIds().contains(node.resolved().nodeId())).findFirst().orElseThrow(SampleInput::invalidSource);
    if (stage.outputPorts().stream().noneMatch(port -> port.logicalPort().nodeId().equals(node.resolved().nodeId())
        && port.logicalPort().portId().value().equals(candidate.sourcePortId()))) throw invalidSource();
    var unit = authority.assignments().stream().filter(item -> item.stageId().equals(stage.stageId().value())
        && InitialRunAuthority.Assignment.ARMED.equals(item.state())).findFirst().orElseThrow(SampleInput::invalidSource);
    var records = new ArrayList<StoredRecord>();
    var keyedDomain=plan.stages().stream().map(item -> item.demands().partition().keyDomain()).filter(Objects::nonNull)
        .findFirst().orElse(null);
    long bytes = 0;
    for (var event : candidate.records()) {
      String payload;
      try {
        CODEC.requireContract(event,contract);
        if (keyedDomain!=null) SampleState.key(keyedDomain.value(),event.entityKey());
        payload = CODEC.encode(event);
      } catch (IllegalArgumentException rejected) {
        throw new RunStartException("SAMPLE_EVENT_CONTRACT_MISMATCH",422);
      }
      byte[] encoded = payload.getBytes(StandardCharsets.UTF_8);
      bytes += encoded.length;
      if (bytes>MAX_BYTES) throw new RunStartException("SAMPLE_INPUT_REQUEST_LIMIT",413);
      records.add(new StoredRecord(records.size()+1,event.eventId().value(),PackageDigest.ofBytes(encoded).value(),payload));
    }
    String profile = node.connector().profile().value();
    String connectorDigest = node.connector().descriptorDigest().value();
    String manifestDigest = digest(run.runSpecFingerprint(),unit.unitId(),profile,connectorDigest,candidate.manifestId(),
        candidate.sourceNodeId(),candidate.sourcePortId(),records);
    var source = new Source(run.operationId(),run.runId(),run.runScope(),run.runSpecFingerprint(),unit.unitId(),
        profile,connectorDigest,candidate.manifestId(),candidate.sourceNodeId(),candidate.sourcePortId(),records.size(),manifestDigest);
    return new Manifest(source,records);
  }

  private static String digest(Source source,List<StoredRecord> records) {
    return digest(source.runSpecFingerprint(),source.unitId(),source.connectorProfile(),source.connectorDigest(),
        source.manifestId(),source.sourceNodeId(),source.sourcePortId(),records);
  }

  private static String digest(String runSpec,String unit,String profile,String connector,String manifest,String node,String port,
      List<StoredRecord> records) {
    var fields = new ArrayList<>(List.of("sample-input-manifest-v1",runSpec,unit,profile,connector,manifest,node,port,
        Integer.toString(records.size())));
    for (var record : records) fields.addAll(List.of(Integer.toString(record.sourcePosition()),record.eventId(),record.eventDigest()));
    return hash(String.join("\n",fields));
  }

  private static String hash(String value) {
    return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value();
  }

  private static RunStartException invalidSource() {
    return new RunStartException("SAMPLE_SOURCE_NOT_IN_RUN_SPEC",409);
  }
}
