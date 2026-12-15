package io.gewu.platform.control.persistence;

import static io.gewu.platform.control.domain.StageExchange.MAX_RETAINED_RECORDS;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.PublicValue.TimestampValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.control.domain.RunStart.Row;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.domain.StageExchange.*;
import io.gewu.platform.json.EventRecordJsonCodec;
import io.gewu.platform.plan.ExecutionPlan;
import io.gewu.platform.plan.ExecutionPlan.*;
import io.gewu.platform.plan.ExecutionRound.Input;
import io.gewu.platform.plan.ExecutionRound.Kind;
import io.gewu.platform.plan.ExecutionRound.LanePosition;
import io.gewu.platform.plan.TimeProfile;
import io.gewu.platform.plan.WorkerPreparationCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 同一 Run 父锁保护出箱接管、变化修订及下游 Lane。原始信封留作恢复证据。 */
final class MyBatisStageExchange {
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();
  private final StageExchangeMapper mapper;
  private final int lifetimePositionLimit;

  MyBatisStageExchange(StageExchangeMapper mapper, int lifetimePositionLimit) {
    this.mapper = Objects.requireNonNull(mapper);
    if (lifetimePositionLimit < 1 || lifetimePositionLimit > MAX_RETAINED_RECORDS) {
      throw new IllegalArgumentException("STAGE_EXCHANGE_LIFETIME_LIMIT_RANGE");
    }
    this.lifetimePositionLimit = lifetimePositionLimit;
  }

  record Settlement(Lane before, Lane after, Input input, TerminalPublication terminal) {}

  static StageSpec source(ExecutionPlan plan) {
    return plan.stages().stream().filter(stage -> stage.role() == Role.SOURCE).findFirst().orElseThrow();
  }

  static StageSpec stage(ExecutionPlan plan, Identity id) {
    return plan.stages().stream().filter(stage -> stage.stageId().equals(id)).findFirst()
        .orElseThrow(() -> conflict("STAGE_EXCHANGE_STAGE_UNKNOWN"));
  }

  static ExchangeSpec outgoing(ExecutionPlan plan, Identity stage) {
    return plan.exchanges().stream().filter(edge -> edge.fromStage().equals(stage)).findFirst()
        .orElseThrow(() -> conflict("STAGE_EXCHANGE_OUTGOING_REQUIRED"));
  }

  static ExchangeSpec incoming(ExecutionPlan plan, Identity stage) {
    return plan.exchanges().stream().filter(edge -> edge.toStage().equals(stage)).findFirst()
        .orElseThrow(() -> conflict("STAGE_EXCHANGE_INCOMING_REQUIRED"));
  }

  static List<StageSpec> operatorStages(ExecutionPlan plan) {
    var ordered = new ArrayList<StageSpec>();
    var cursor = stage(plan, outgoing(plan, source(plan).stageId()).toStage());
    while (cursor.role() == Role.OPERATOR) {
      if (ordered.contains(cursor)) throw conflict("STAGE_EXCHANGE_CYCLE");
      ordered.add(cursor);
      cursor = stage(plan, outgoing(plan, cursor.stageId()).toStage());
    }
    if (cursor.role() != Role.SINK) throw conflict("STAGE_EXCHANGE_SINK_REQUIRED");
    return List.copyOf(ordered);
  }

  static boolean ingress(ExecutionPlan plan, StageSpec stage) {
    return incoming(plan, stage.stageId()).fromStage().equals(source(plan).stageId());
  }

  void data(Row run, ExchangeSpec edge, String evidence, String cause, String payload, boolean bounded) {
    var event = EVENTS.decode(payload);
    EVENTS.requireContract(event, edge.edge().contract());
    append(run, edge, evidence, cause, null, payload, event, bounded);
  }

  void watermark(Row run, ExchangeSpec edge, String evidence, String cause, TimestampValue watermark, boolean bounded) {
    append(run, edge, evidence, cause, Objects.requireNonNull(watermark), null, null, bounded);
  }

  private void append(Row run, ExchangeSpec edge, String evidence, String cause, TimestampValue watermark,
      String payload, EventRecord event, boolean bounded) {
    new PackageDigest(evidence);
    String link = edge.exchangeId().value();
    var lane = mapper.lane(run.operationId(), link);
    String delivery = deliveryId(run, link, cause);
    var previous = mapper.byId(run.operationId(), delivery);
    if (previous != null) {
      var original = read(previous);
      // 原触发已接管时只返同一责任，禁止把新内容写入原位置。
      if (!link.equals(previous.exchangeId()) || !evidence.equals(previous.producerDigest())
          || original.kind() != (event == null ? Kind.WATERMARK : Kind.DATA)
          || !Objects.equals(watermark, original.watermark()) || !Objects.equals(payload, original.eventPayload())) {
        throw conflict("STAGE_EXCHANGE_DELIVERY_CONFLICT");
      }
      return;
    }
    if (bounded && mapper.terminalForExchange(run.operationId(), link) != null) {
      throw conflict("STAGE_EXCHANGE_ALREADY_ENDED");
    }

    if (event != null && event.change() instanceof RecordChange.Upsert upsert) {
      if (!event.entityKey().equals(new TextValue(upsert.resultKey().value()))
          || !event.eventTime().equals(event.payload().values().get("effectiveTime"))) {
        throw conflict("STAGE_EXCHANGE_UPDATE_KEY_OR_TIME_MISMATCH");
      }
      String key = upsert.resultKey().value();
      long revision = positiveRevision(upsert.revision().value());
      String eventDigest = revisionDigest(event);
      var prior = mapper.revision(run.operationId(), link, key);
      if (prior == null && revision != 1) throw conflict("STAGE_EXCHANGE_REVISION_GAP");
      if (prior != null && !prior.admits(revision, eventDigest)) return;
      if (mapper.saveRevision(new RevisionHead(run.operationId(), link, key, revision, eventDigest)) < 1) {
        throw conflict("STAGE_EXCHANGE_REVISION_WRITE_FAILED");
      }
    }

    lane = ensureLane(run, link, lane);
    Long at = millis(watermark);
    if (at != null && at.equals(lane.admittedWatermark())) return;
    write(run, edge, lane, delivery, evidence, payload == null ? Kind.WATERMARK : Kind.DATA, watermark, payload);
  }

  void end(Row run, Identity stage, ExchangeSpec edge, String evidence, String cause, TimestampValue analysisEnd,
      TimestampValue producerPublication, int acknowledgedUnits) {
    new PackageDigest(evidence);
    String link = edge.exchangeId().value();
    var original = mapper.terminalForExchange(run.operationId(), link);
    if (original != null) {
      if (!stage.value().equals(original.stageId()) || !cause.equals(original.causeId())
          || !evidence.equals(original.evidenceDigest())
          || millis(analysisEnd) != original.analysisEndMillis()
          || millis(producerPublication) != original.publicationMillis() || acknowledgedUnits != original.acknowledgedUnits()) {
        throw conflict("STAGE_EXCHANGE_END_CONFLICT");
      }
      requireTerminal(run, original, mapper.byId(run.operationId(), original.deliveryId()));
      return;
    }

    var lane = ensureLane(run, link, mapper.lane(run.operationId(), link));
    // 终结只扫描一次受限的本边前缀。下游 P 必须包含本边实际接管的最大业务时间与已发布 W。
    var target = terminalTarget(run, lane, analysisEnd, producerPublication);
    var delivery = terminalId(run, stage.value(), link, cause, evidence, millis(analysisEnd),
        millis(producerPublication), millis(target), acknowledgedUnits);
    write(run, edge, lane, delivery, evidence, Kind.INPUT_END, null, null);
    changed(mapper.insertTerminalPublication(new TerminalPublication(run.operationId(), stage.value(), link, cause,
        evidence, delivery, millis(analysisEnd), millis(producerPublication), millis(target), acknowledgedUnits)));
  }

  private TimestampValue terminalTarget(Row run, Lane lane, TimestampValue analysisEnd, TimestampValue publication) {
    var prior = mapper.edgeDeliveries(run.operationId(), lane.exchangeId());
    if (prior.size() != lane.admitted()) throw conflict("STAGE_EXCHANGE_MATERIAL_MISSING");
    var latest = publication;
    long position = 0;
    for (var row : prior) {
      var original = read(row);
      if (row.position() != ++position || original.kind() == Kind.INPUT_END) {
        throw conflict("STAGE_EXCHANGE_MATERIAL_BINDING_MISMATCH");
      }
      if (original.kind() != Kind.DATA) continue;
      var timestamp = EVENTS.decode(original.eventPayload()).eventTime();
      if (timestamp.instant().isAfter(latest.instant())) latest = timestamp;
    }
    var watermark = lane.admittedWatermark() == null ? null : Instant.ofEpochMilli(lane.admittedWatermark());
    var before = watermark == null ? null : new TimestampValue(watermark.getEpochSecond(), watermark.getNano());
    try {
      return TimeProfile.POINT_EVENT_TIME_MS_V1.finalPublication(analysisEnd, before, latest);
    } catch (IllegalArgumentException overflow) {
      throw conflict("FINAL_PUBLICATION_TIME_OVERFLOW");
    }
  }

  private Lane ensureLane(Row run, String link, Lane lane) {
    if (lane != null) return lane;
    var initial = Lane.initial(run.operationId(), link);
    changed(mapper.insertLane(initial));
    return initial;
  }

  private void write(Row run, ExchangeSpec edge, Lane lane, String delivery, String evidence, Kind kind,
      TimestampValue watermark, String payload) {
    // 额度按边的累计接管位置判断。已结算位置仍是有效恢复材料。
    var next = lane.admit(millis(watermark), lifetimePositionLimit);
    var position = new LanePosition(edge.exchangeId(), 1, next.admitted(), edge.exchangeId(), next.admitted());
    var input = new Input(kind, position, new Identity(delivery), watermark, payload);
    String bytes = WorkerPreparationCodec.write(input);
    changed(mapper.insertDelivery(new Delivery(run.operationId(), lane.exchangeId(), next.admitted(), delivery, evidence,
        digest(bytes), bytes)));
    changed(mapper.updateLane(lane, next));
  }

  Settlement head(Row run, ExchangeSpec edge) {
    var lane = mapper.lane(run.operationId(), edge.exchangeId().value());
    if (lane == null || lane.settled() == lane.admitted()) return null;
    var stored = mapper.at(run.operationId(), lane.exchangeId(), lane.settled() + 1);
    if (stored == null) throw conflict("STAGE_EXCHANGE_MATERIAL_MISSING");
    var input = read(stored);
    TerminalPublication proof = null;
    if (input.kind() == Kind.INPUT_END) {
      proof = mapper.terminalForExchange(run.operationId(), lane.exchangeId());
      requireTerminal(run, proof, stored);
      if (stored.position() != lane.admitted()) throw conflict("STAGE_EXCHANGE_END_MATERIAL_MISMATCH");
    }
    return new Settlement(lane, lane.settle(stored.position(), millis(input.watermark())), input, proof);
  }

  Map<String, Long> settledCut(Row run, ExchangeSpec edge) {
    String exchange = edge.exchangeId().value();
    var lane = mapper.lane(run.operationId(), exchange);
    return Map.of(exchange, lane == null ? 0L : lane.settled());
  }

  List<Settlement> lookAhead(Settlement head, int limit) {
    var lane = head.before();
    long last = Math.min(lane.admitted(), lane.settled() + limit);
    var rows = mapper.deliveryPrefix(lane.operationId(), lane.exchangeId(), lane.settled(), limit);
    if (rows.size() != last - lane.settled()) throw conflict("STAGE_EXCHANGE_MATERIAL_MISSING");

    var data = new ArrayList<Settlement>();
    long expected = lane.settled();
    for (var row : rows) {
      if (row.position() != ++expected) throw conflict("STAGE_EXCHANGE_SETTLEMENT_OUT_OF_ORDER");
      var input = read(row);
      if (input.kind() != Kind.DATA) break;
      if (input.equals(head.input())) continue;
      data.add(new Settlement(lane, lane, input, null));
    }
    return List.copyOf(data);
  }

  void settle(Settlement receipt) { changed(mapper.updateLane(receipt.before(), receipt.after())); }

  boolean settled(Row run, String cause) {
    var stored = mapper.byId(run.operationId(), cause);
    if (stored == null) return false;
    var lane = mapper.lane(run.operationId(), stored.exchangeId());
    return lane != null && stored.position() <= lane.settled();
  }

  void requireReplay(Row run, Input expected) {
    var row = mapper.byId(run.operationId(), expected.deliveryId().value());
    if (row == null || !read(row).equals(expected)) throw conflict("STAGE_EXCHANGE_RECOVERY_MATERIAL_MISSING");
    if (expected.kind() == Kind.INPUT_END) {
      requireTerminal(run, mapper.terminalForExchange(run.operationId(), row.exchangeId()), row);
    }
  }

  String recoveryDigest(Row run, boolean bounded) {
    var lanes = mapper.lanes(run.operationId());
    var deliveries = mapper.deliveries(run.operationId());
    deliveries.forEach(MyBatisStageExchange::read);
    var publications = mapper.publications(run.operationId());
    if (!bounded) return digest(WorkerPreparationCodec.write(List.of(lanes, deliveries, publications)));
    var terminals = mapper.terminalPublications(run.operationId());
    var terminalRows = new java.util.HashMap<String, Delivery>();
    for (var row : deliveries) {
      if (read(row).kind() == Kind.INPUT_END) terminalRows.put(row.deliveryId(), row);
    }
    for (var terminal : terminals) requireTerminal(run, terminal, terminalRows.remove(terminal.deliveryId()));
    if (!terminalRows.isEmpty()) throw conflict("STAGE_EXCHANGE_END_MATERIAL_MISMATCH");
    return digest(WorkerPreparationCodec.write(List.of(lanes, deliveries, publications, terminals)));
  }

  void terminal(Terminal error) { changed(mapper.insertTerminal(error)); }

  void publish(Row run, Identity stage, String cause, String evidence, TimestampValue watermark, int acknowledgedUnits) {
    var publication = new Publication(run.operationId(), stage.value(), cause, evidence, millis(watermark), acknowledgedUnits);
    var original = mapper.publication(run.operationId(), stage.value(), cause);
    if (original == null) changed(mapper.insertPublication(publication));
    else if (!original.equals(publication)) throw conflict("STAGE_EXCHANGE_PUBLICATION_CONFLICT");
  }

  boolean published(Row run, Identity stage, String cause, TimestampValue watermark) {
    var proof = mapper.publication(run.operationId(), stage.value(), cause);
    return proof != null && proof.watermarkMillis() == millis(watermark);
  }

  TerminalPublication endPublication(Row run, ExchangeSpec edge) {
    var proof = mapper.terminalForExchange(run.operationId(), edge.exchangeId().value());
    if (proof != null) requireTerminal(run, proof, mapper.byId(run.operationId(), proof.deliveryId()));
    return proof;
  }

  boolean hasOutstanding(Row run) {
    return mapper.lanes(run.operationId()).stream().anyMatch(lane -> lane.admitted() != lane.settled());
  }

  private static void requireTerminal(Row run, TerminalPublication proof, Delivery row) {
    if (proof == null || row == null || !proof.operationId().equals(row.operationId())
        || !proof.exchangeId().equals(row.exchangeId()) || !proof.deliveryId().equals(row.deliveryId())
        || !proof.evidenceDigest().equals(row.producerDigest()) || read(row).kind() != Kind.INPUT_END
        || !proof.deliveryId().equals(terminalId(run, proof.stageId(), proof.exchangeId(), proof.causeId(),
            proof.evidenceDigest(), proof.analysisEndMillis(), proof.publicationMillis(), proof.targetMillis(),
            proof.acknowledgedUnits()))) {
      throw conflict("STAGE_EXCHANGE_END_MATERIAL_MISMATCH");
    }
  }

  private static Input read(Delivery row) {
    if (!digest(row.inputPayload()).equals(row.inputDigest())) throw conflict("STAGE_EXCHANGE_MATERIAL_DIGEST_MISMATCH");
    var input = WorkerPreparationCodec.read(row.inputPayload().getBytes(StandardCharsets.UTF_8), Input.class);
    var position = input.position();
    if (!row.deliveryId().equals(input.deliveryId().value()) || !row.exchangeId().equals(position.laneId().value())
        || !row.exchangeId().equals(position.sourcePartition().value()) || position.sourceEpoch() != 1
        || position.sourcePosition() != row.position() || position.laneSequence() != row.position()) {
      throw conflict("STAGE_EXCHANGE_MATERIAL_BINDING_MISMATCH");
    }
    return input;
  }

  private static long positiveRevision(String value) {
    try {
      long revision = Long.parseLong(value);
      if (revision > 0 && value.equals(Long.toString(revision))) return revision;
    } catch (NumberFormatException malformed) {
      throw conflict("STAGE_EXCHANGE_REVISION_INVALID");
    }
    throw conflict("STAGE_EXCHANGE_REVISION_INVALID");
  }

  private static Long millis(TimestampValue watermark) { return watermark == null ? null : watermark.instant().toEpochMilli(); }
  private static String deliveryId(Row run, String link, String cause) {
    return "exchange-" + digest(String.join("\n", "stage-exchange-v1", run.runScope(), link, cause)).substring(7);
  }
  private static String terminalId(Row run, String stage, String link, String cause, String evidence, long horizon,
      long publication, long target, int acknowledged) {
    // 终结信封与 H/P 证据互相绑定。重开后任一证据误换，原位置仍不可重放。
    return "exchange-end-" + digest(String.join("\n", "stage-exchange-end-v1", run.runScope(), stage, link, cause, evidence,
        Long.toString(horizon), Long.toString(publication), Long.toString(target), Integer.toString(acknowledged))).substring(7);
  }
  static String revisionDigest(EventRecord event) {
    // 同一结果修订的业务内容独立于传输 ID 和追踪引用。已接管的原始信封仍逐字节校验。
    return digest(EVENTS.encode(new EventRecord(new Identity("revision-content"), event.value(), Map.of())));
  }
  private static String digest(String value) { return PackageDigest.ofBytes(value.getBytes(StandardCharsets.UTF_8)).value(); }
  private static RunStartException conflict(String code) { return new RunStartException(code, 409); }
  private static void changed(int rows) { if (rows != 1) throw conflict("STAGE_EXCHANGE_WRITE_CONFLICT"); }
}
