package io.gewu.platform.json;

import io.gewu.platform.contracts.EventContract;
import io.gewu.platform.contracts.EventRecord;
import io.gewu.platform.contracts.IntervalCoverageContract;
import io.gewu.platform.contracts.PublicValue.TextValue;
import io.gewu.platform.contracts.RecordChange;
import io.gewu.platform.contracts.ValueType;
import java.math.BigInteger;
import java.util.TreeMap;

/** 稳定保存原事件与完整更新。版本顺序及重放责任由交换持有者核对。 */
public final class EventRecordJsonCodec {
  private final PublicValueJsonCodec values = new PublicValueJsonCodec();

  public String encode(EventRecord event) {
    changeMode(event);
    return JsonSupport.write(RecordWire.writeStable(event));
  }

  public EventRecord decode(String body) {
    return EventRecord.class.cast(RecordWire.read(JsonSupport.parse(body), EventRecord.class, ""));
  }

  public void requireContract(EventRecord event, EventContract contract) {
    var modes = contract.changeSemantics();
    if (!contract.recordKinds().contains(event.recordKind()) || !modes.modes().contains(changeMode(event))
        || !contract.qualityCodes().containsAll(event.quality().flags())) {
      throw new WireException("/value", "event kind, change or quality is outside the declared contract");
    }
    if (event.change() instanceof RecordChange.Upsert change) {
      if (!modes.completeChanges() || modes.resultKeyFields().size() != 1) {
        throw new WireException("/value/change", "complete update with a single result key field required");
      }
      String resultField = modes.resultKeyFields().get(0);
      var resultKey = "entityKey".equals(resultField) ? event.entityKey() : event.payload().values().get(resultField);
      if (!(resultKey instanceof TextValue text) || !text.value().equals(change.resultKey().value())) {
        throw new WireException("/value/change/resultKey", "update identity does not match the declared result key");
      }
    }

    var time = event.eventTime();
    var nanos = BigInteger.valueOf(time.epochSeconds()).multiply(BigInteger.valueOf(1_000_000_000))
        .add(BigInteger.valueOf(time.nanoAdjustment()));
    if (contract.timeSemantics().domain() != EventContract.TimeDomain.EVENT_TIME
        || nanos.remainder(BigInteger.valueOf(contract.timeSemantics().quantumNanos())).signum() != 0) {
      throw new WireException("/value/eventTime", "event time outside declared precision");
    }
    var fields = new TreeMap<String, ValueType.FieldSpec>();
    contract.fieldsFor(event.recordKind()).forEach((key, field) -> fields.put(key, new ValueType.FieldSpec(field.type(), field.required())));
    values.encode(event.payload(), new ValueType.ObjectType(fields));
    try {
      if (IntervalCoverageContract.matches(contract)) {
        IntervalCoverageContract.read(event);
      } else if (IntervalCoverageContract.matchesMode(contract)) {
        IntervalCoverageContract.readMode(event);
      }
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      throw new WireException("/value/payload", "invalid interval or coverage semantics");
    }
  }

  static void requireAppend(EventRecord event) {
    if (!(event.change() instanceof RecordChange.Append)) {
      throw new WireException("/value/change", "unsupported record change");
    }
  }

  private static EventContract.ChangeMode changeMode(EventRecord event) {
    if (event.change() instanceof RecordChange.Append) return EventContract.ChangeMode.APPEND;
    if (event.change() instanceof RecordChange.Upsert) return EventContract.ChangeMode.UPSERT;
    throw new WireException("/value/change", "unsupported record change");
  }
}
