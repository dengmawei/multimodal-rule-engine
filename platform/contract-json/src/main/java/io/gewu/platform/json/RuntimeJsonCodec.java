package io.gewu.platform.json;

import static io.gewu.platform.json.RuntimeIdentities.*;

import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.RuntimeCommit.*;
import io.gewu.platform.sdk.TimerEvent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;

/**
 * 仅处理封闭的运行消息。调用端按通道指定根类型，报文不能指定 Java 类、写权或反序列化入口。
 * 现有身份、摘要、来源、状态编码引用与数值都走原 RecordWire，不改公共注册表。
 */
public final class RuntimeJsonCodec {
  /** v1 只读视图。没有原始证据时不能从采样时间或提交回执推导这些能力。 */
  public enum Missing {
    FIRST_RECEIPT, BRANCH_TAKEOVER, RUNTIME_TIMER, TRUSTED_PROGRESS, FINALIZATION,
    STATE_FORMAT, ORIGINAL_ATTEMPT, TARGET_CONFIRMATION
  }

  public record Legacy<T>(T value) {
    public Legacy {
      if (!(value instanceof SamplingEvent || value instanceof SamplingReceipt))
        throw new IllegalArgumentException("LEGACY_SAMPLING_REQUIRED");
    }
    public Set<Missing> missing() { return Set.of(Missing.values()); }
  }

  public Legacy<SamplingEvent> readLegacyEvent(String json) {
    return new Legacy<>(new SamplingEventJsonCodec().readEvent(json));
  }

  public Legacy<SamplingReceipt> readLegacyReceipt(String json) {
    return new Legacy<>(new SamplingEventJsonCodec().readReceipt(json));
  }

  public RuntimeWindow.Domain legacyTimerDomain(TimerEvent timer) {
    Objects.requireNonNull(timer);
    return RuntimeWindow.Domain.EVENT_TIME;
  }

  private static final Set<Class<?>> ROOTS = Set.of(RuntimeMessage.class.getPermittedSubclasses());
  private static final Set<Class<?>> PARTS = Set.of(
      RuntimeWindow.Marker.class, Boundary.class, Partition.class, Input.class, Action.class,
      BusinessKey.class, Calculation.class, Result.class, Target.class, Handoff.class,
      RuntimeDelivery.Confirmation.class);

  public String write(RuntimeMessage message) {
    if (message instanceof RuntimeDelivery delivery) requireAttempt(delivery);
    return JsonSupport.write(encode(Objects.requireNonNull(message)));
  }

  public <T extends RuntimeMessage> T read(String json, Class<T> type) {
    if (!ROOTS.contains(type)) throw new WireException("", "concrete runtime type required");
    var root = JsonSupport.parse(json);
    if (JsonSupport.integer(root.get("formatVersion"), "/formatVersion") != RuntimeMessage.VERSION)
      throw new WireException("/formatVersion", "UNSUPPORTED_VERSION", "Unsupported runtime version");

    var message = type.cast(decode(root, type, ""));
    if (message instanceof RuntimeDelivery delivery) requireAttempt(delivery);
    return message;
  }

  /** 按紧凑规范 UTF-8 取摘要，保留原候选中的许可与代次。查证时不得改成新持有者。 */
  public Boundary reference(RuntimeCommit frame) {
    return new Boundary(frame.predecessor().partition(), frame.ownerEpoch(), frame.commitSeq(),
        PackageDigest.ofBytes(write(frame).getBytes(StandardCharsets.UTF_8)));
  }

  /** 仅在排除原提交后复用原责任和全部业务材料，换权只替换当前许可。 */
  public RuntimeCommit retry(RuntimeCommit original, Lookup answer, Authority authority) {
    if (answer.decide(reference(original)) != Decision.RECHECK_FOR_RETRY)
      throw new IllegalStateException("COMMIT_RETRY_FORBIDDEN");
    if (authority.permitId() == null || authority.ownerEpoch() < original.ownerEpoch()
        || authority.ownerEpoch() == original.ownerEpoch() && !authority.permitId().equals(original.permitId()))
      throw new IllegalStateException("FENCED_WRITER");

    var retry = new RuntimeCommit(original.formatVersion(), original.predecessor(),
        authority.ownerEpoch(), authority.permitId(), original.commitSeq(), original.inputs(),
        original.stateFormat(), original.stateDigest(), original.pendingActions(),
        original.calculations(), original.handoffs());
    retry.requireAppend(authority);
    return retry;
  }

  /** 输入段恰为一个 v1 采样组时，核对原文、解析声明和触发。批量输入需宿主另核整段摘要。 */
  public void requireSample(RuntimeCommit frame, int inputIndex, int calculationIndex, SamplingEvent event) {
    var actual = frame.calculations().get(calculationIndex);
    var bytes = new SamplingEventJsonCodec().writeEvent(event).getBytes(StandardCharsets.UTF_8);
    if (!frame.predecessor().partition().spaceId().equals(event.rule().device().source().spaceId())
        || !frame.inputs().get(inputIndex).inputDigest().equals(PackageDigest.ofBytes(bytes))
        || !actual.equals(sampling(event, actual.key().domain(), actual.results())))
      throw new IllegalArgumentException("SAMPLING_IDENTITY_MISMATCH");
  }

  public Transfer transfer(RuntimeCommit frame, Lookup proof, int ordinal) {
    var boundary = requireCommitted(frame, proof);
    var route = frame.handoffs().get(ordinal);
    var source = frame.calculations().get(route.calculationIndex());
    return new Transfer(RuntimeMessage.VERSION, boundary, ordinal, source.key(), source.triggerId(), route);
  }

  /** 原始责任跟随已确认的计算提交。仅凭一个格式正确的目标回执不能补建责任。 */
  public void requireDelivery(RuntimeCommit frame, Lookup proof, RuntimeDelivery delivery) {
    requireAttempt(delivery);
    var boundary = requireCommitted(frame, proof);
    if (!boundary.equals(delivery.committed())) throw new IllegalArgumentException("COMMIT_REFERENCE_MISMATCH");

    for (var calculation : frame.calculations()) {
      for (var result : calculation.results()) {
        if (outputId(boundary.partition(), calculation.key(), result).equals(delivery.outputId())
            && result.targets().contains(delivery.target())) return;
      }
    }
    throw new IllegalArgumentException("UNKNOWN_DELIVERY_EFFECT");
  }

  private Boundary requireCommitted(RuntimeCommit frame, Lookup proof) {
    var boundary = reference(frame);
    if (proof.decide(boundary) != Decision.RESTORE_COMMITTED)
      throw new IllegalStateException("UNCONFIRMED_COMMIT");
    return boundary;
  }

  private static boolean local(Class<?> type) { return ROOTS.contains(type) || PARTS.contains(type); }

  private static Object encode(Object value) {
    if (value instanceof List<?> list) return list.stream().map(RuntimeJsonCodec::encode).toList();
    if (!local(value.getClass())) return RecordWire.writeStable(value);

    var fields = new TreeMap<String, Object>();
    for (var field : value.getClass().getRecordComponents()) {
      try {
        var part = field.getAccessor().invoke(value);
        if (part != null) fields.put(field.getName(), encode(part));
      } catch (ReflectiveOperationException error) {
        throw new IllegalStateException(error);
      }
    }
    return fields;
  }

  private static Object decode(JsonNode node, Type type, String path) {
    if (node == null || node.isNull()) return RecordWire.read(node, type, path);
    if (type instanceof ParameterizedType list && list.getRawType() == List.class) {
      if (!node.isArray()) throw new WireException(path, "array required");
      var parts = new ArrayList<>();
      for (int i = 0; i < node.size(); i++)
        parts.add(decode(node.get(i), list.getActualTypeArguments()[0], path + "/" + i));
      return parts;
    }
    if (!(type instanceof Class<?> cls) || !local(cls)) return RecordWire.read(node, type, path);

    var fields = cls.getRecordComponents();
    var names = new HashSet<String>();
    for (var field : fields) names.add(field.getName());
    JsonSupport.fields(node, path, names, Set.of());
    var values = new Object[fields.length];
    var types = new Class<?>[fields.length];
    for (int i = 0; i < fields.length; i++) {
      var field = fields[i];
      types[i] = field.getType();
      values[i] = decode(node.get(field.getName()), field.getGenericType(), path + "/" + field.getName());
    }
    try {
      return cls.getConstructor(types).newInstance(values);
    } catch (InvocationTargetException error) {
      throw new WireException(path, "Invalid runtime contract");
    } catch (ReflectiveOperationException error) {
      throw new IllegalStateException(error);
    }
  }
}
