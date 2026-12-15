package io.gewu.platform.plan;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.PackageDigest;
import io.gewu.platform.json.EventRecordJsonCodec;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 调试来源的不可变输入。来源步骤持有自己的身份，业务记录里的 eventId 允许在不同步骤出现。 */
public record DebugFixture(List<String> partitions, long rangeStartMillis, long rangeEndMillis,
    Long initialClockMillis, List<Step> steps, List<Expected> expected, int resultLimit) {
  private static final int MAX_STEPS = 1024;
  private static final int MAX_BYTES = 1_048_576;
  private static final EventRecordJsonCodec EVENTS = new EventRecordJsonCodec();

  public enum Kind {
    DATA, WATERMARK, INPUT_IDLE, INPUT_RESUME, INPUT_END,
    ADVANCE_PROCESSING_TIME, RELEASE_MOCK_RESPONSE
  }

  public record Step(String id, Kind kind, String partition, String event, Long millis,
      String afterData, String mockArea) {
    public Step {
      new Identity(id);
      Objects.requireNonNull(kind);
      boolean source = switch (kind) {
        case DATA, WATERMARK, INPUT_IDLE, INPUT_RESUME, INPUT_END -> true;
        default -> false;
      };
      require(source == (partition != null), "DEBUG_STEP_PARTITION_INVALID");
      if (source) new Identity(partition);
      require((kind == Kind.DATA) == (event != null), "DEBUG_STEP_EVENT_INVALID");
      if (event != null) {
        require(event.getBytes(StandardCharsets.UTF_8).length <= SampleRound.MAX_EVENT_BYTES, "DEBUG_EVENT_LIMIT");
        event = EVENTS.encode(EVENTS.decode(event));
      }
      require((kind == Kind.WATERMARK || kind == Kind.ADVANCE_PROCESSING_TIME) == (millis != null),
          "DEBUG_STEP_TIME_INVALID");
      if (afterData != null) new Identity(afterData);
      require(!source || afterData == null, "DEBUG_STEP_WAIT_INVALID");
      require((kind == Kind.RELEASE_MOCK_RESPONSE) == (mockArea != null), "DEBUG_RESPONSE_INVALID");
      if (mockArea != null) require(afterData != null && !mockArea.isBlank() && mockArea.length() <= 256,
          "DEBUG_RESPONSE_INVALID");
    }
  }

  /** 对精确捕获的业务记录建立多重集断言，跨 Unit 的输出到达顺序不参与判断。 */
  public record Expected(String recordKind, String entity, String field, String taggedValue, int occurrences) {
    public Expected {
      new Identity(recordKind);
      new Identity(entity);
      require(field != null && field.matches("[A-Za-z][A-Za-z0-9_.-]{0,127}"), "DEBUG_ASSERT_FIELD_INVALID");
      require(taggedValue != null && taggedValue.length() <= 8192, "DEBUG_ASSERT_VALUE_INVALID");
      var codec = new io.gewu.platform.json.PublicValueJsonCodec();
      taggedValue = codec.encodeTagged(codec.decodeTagged(taggedValue));
      require(occurrences >= 0, "DEBUG_ASSERT_COUNT_INVALID");
    }
  }

  public DebugFixture {
    partitions = List.copyOf(partitions);
    steps = List.copyOf(steps);
    expected = List.copyOf(expected);
    require(rangeStartMillis < rangeEndMillis && !partitions.isEmpty() && partitions.size() <= 64,
        "DEBUG_FIXTURE_RANGE_INVALID");
    partitions.forEach(Identity::new);
    require(new HashSet<>(partitions).size() == partitions.size(), "DEBUG_FIXTURE_PARTITION_DUPLICATE");
    partitions = partitions.stream().sorted().toList();
    require(steps.size() <= MAX_STEPS && expected.size() <= 128 && resultLimit >= 1 && resultLimit <= 100,
        "DEBUG_FIXTURE_LIMIT");

    var ids = new HashSet<String>();
    var data = new HashSet<String>();
    var closed = new HashSet<String>();
    var idle = new HashSet<String>();
    var watermarks = new HashMap<String,Long>();
    Long clock = initialClockMillis;
    for (var step : steps) {
      require(ids.add(step.id()), "DEBUG_FIXTURE_STEP_DUPLICATE");
      var source = step.partition();
      if (source != null) require(partitions.contains(source) && !closed.contains(source), "DEBUG_SOURCE_CLOSED_OR_UNKNOWN");
      if (step.afterData() != null) require(data.contains(step.afterData()), "DEBUG_WAIT_INPUT_UNKNOWN");
      switch (step.kind()) {
        case DATA -> {
          require(!idle.contains(source), "DEBUG_SOURCE_IDLE");
          data.add(step.id());
        }
        case WATERMARK -> {
          Long prior = watermarks.put(source, step.millis());
          require(!idle.contains(source) && (prior == null || step.millis() >= prior), "DEBUG_WATERMARK_INVALID");
        }
        case INPUT_IDLE -> require(idle.add(source), "DEBUG_SOURCE_ALREADY_IDLE");
        case INPUT_RESUME -> require(idle.remove(source), "DEBUG_SOURCE_ALREADY_ACTIVE");
        case INPUT_END -> closed.add(source);
        case ADVANCE_PROCESSING_TIME -> {
          require(clock != null && step.millis() >= clock, "DEBUG_CLOCK_INVALID");
          clock = step.millis();
        }
        case RELEASE_MOCK_RESPONSE -> { /* 服务端在已确认请求上应用该步骤。 */ }
      }
    }
    require(WorkerPreparationCodec.write(List.of(partitions,steps,expected)).getBytes(StandardCharsets.UTF_8).length
        <= MAX_BYTES, "DEBUG_FIXTURE_LIMIT");
  }

  public PackageDigest digest() {
    return PackageDigest.ofBytes(WorkerPreparationCodec.write(this).getBytes(StandardCharsets.UTF_8));
  }

  private static void require(boolean condition, String code) {
    if (!condition) throw new IllegalArgumentException(code);
  }
}
