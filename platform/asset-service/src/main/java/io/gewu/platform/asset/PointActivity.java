package io.gewu.platform.asset;

import io.gewu.platform.asset.PointProduction.Key;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.MultiRoleSnapshot.BusinessPointKey;
import io.gewu.platform.contracts.PointEvent;
import io.gewu.platform.contracts.Revision;
import java.time.Instant;
import java.util.*;

/** 已提交点流的有界观测。位置按单点连续编号，订阅确认来自原消费者，不能按目标投递次数推算。 */
public final class PointActivity {
  private PointActivity() {}

  public enum Mode { RESIDENT, FIRST, RESTORED }

  /** 受信宿主提供最后一页连续事件和真实确认区间，禁止把补读中间页或过期旧值发布为正常。 */
  public static Window committed(BusinessPointKey point, long epoch, long sequence, Instant observedAt,
                                 long head, List<PointEvent> page, List<Cursor> cursors) {
    if (page.isEmpty() || page.size() > 1000) throw new IllegalArgumentException("INVALID_POINT_WINDOW");
    var last = page.get(page.size() - 1);
    if (observedAt.isBefore(Instant.parse(last.effectiveAt())))
      throw new IllegalArgumentException("POINT_TIME_MISMATCH");
    var events = new ArrayList<Event>();
    long position = head - page.size();
    for (var entry : page) {
      if (!point.equals(entry.point()) || !last.binding().equals(entry.binding())
          || ++position != entry.position()) throw new IllegalArgumentException("POINT_WINDOW_GAP");
      var cause = entry.cause();
      events.add(new Event(entry.position(), entry.eventId().value(), entry.sampleTime(), entry.value(),
          entry.invalidReason(), cause == null ? null : new Key(cause.assetId().value(), cause.businessPointId().value())));
    }
    if (last.value() != null && !observedAt.isBefore(Instant.parse(last.expiresAt())))
      throw new IllegalArgumentException("POINT_EXPIRY_PENDING");
    return new Window(last.binding().value(), epoch, sequence, observedAt.toString(), events, cursors);
  }

  public record Event(long position, String eventId, String sampleTime, String value, String invalidReason,
                      Key cause) {
    public Event {
      new Identity(eventId);
      Instant.parse(sampleTime);
      if (position < 1 || (value == null) == (invalidReason == null) || value != null && value.length() > 1024)
        throw new IllegalArgumentException("INVALID_POINT_EVENT");
      if (invalidReason != null) new Identity(invalidReason);
      else if (cause != null) throw new IllegalArgumentException("INVALID_POINT_CAUSE");
    }
  }

  /** 首次起点本身只初始化。恢复区间左开右闭，只有已确认部分能计入补读。 */
  public record Cursor(String id, Mode mode, long startAfter, long confirmed, long resumeAfter, long resumeThrough) {
    public Cursor {
      new Identity(id);
      Objects.requireNonNull(mode);
      if (startAfter < 0 || confirmed < startAfter || (mode == Mode.RESTORED
          ? resumeAfter < startAfter || resumeThrough < resumeAfter || confirmed < resumeAfter
          : resumeAfter != 0 || resumeThrough != 0)) throw new IllegalArgumentException("INVALID_POINT_CURSOR");
    }
  }

  public record Window(String bindingRevision, long epoch, long sequence, String observedAt,
                       List<Event> events, List<Cursor> cursors) {
    public Window {
      new Revision(bindingRevision);
      Instant.parse(observedAt);
      events = List.copyOf(events);
      cursors = List.copyOf(cursors);
      if (epoch < 1 || sequence < 1 || events.isEmpty() || events.size() > 1000 || cursors.size() > 256 ||
          cursors.stream().map(Cursor::id).distinct().count() != cursors.size())
        throw new IllegalArgumentException("INVALID_POINT_WINDOW");
      long position = 0;
      var ids = new HashSet<String>();
      for (var event : events) {
        if (event.position <= position || !ids.add(event.eventId)) throw new IllegalArgumentException("POINT_ORDER");
        position = event.position;
      }
      for (var cursor : cursors)
        if (cursor.confirmed > position || cursor.resumeThrough > position)
          throw new IllegalArgumentException("POINT_HEAD_MISSING");
    }

    boolean advances(Window previous) {
      if (previous == null) return true;
      if (equals(previous)) return false;
      if (epoch < previous.epoch || epoch == previous.epoch && sequence <= previous.sequence ||
          last().position < previous.last().position) throw new IllegalArgumentException("STALE_POINT_WINDOW");
      var byPosition = new HashMap<Long, Event>();
      for (var event : previous.events) byPosition.put(event.position, event);
      for (var event : events) {
        var old = byPosition.get(event.position);
        if (old != null && !old.equals(event)) throw new IllegalArgumentException("POINT_EVENT_CONFLICT");
      }
      var progress = new HashMap<String, Cursor>();
      for (var cursor : previous.cursors) progress.put(cursor.id, cursor);
      for (var cursor : cursors) {
        var old = progress.get(cursor.id);
        if (old != null && (cursor.confirmed < old.confirmed || cursor.startAfter != old.startAfter))
          throw new IllegalArgumentException("POINT_CURSOR_REGRESSION");
      }
      return true;
    }

    private Event last() { return events.get(events.size() - 1); }

    View view() {
      var subscriptions = new ArrayList<Subscription>();
      for (var cursor : cursors) {
        long next = cursor.startAfter;
        int count = 0, recovered = 0, invalidations = 0;
        boolean invalid = false;
        String state = "CURRENT";
        for (var event : events) {
          if (event.position <= cursor.startAfter) {
            invalid = event.invalidReason != null;
            continue;
          }
          if (event.position != next + 1) {
            state = next < events.get(0).position - 1 ? "RETENTION" : "GAP";
            break;
          }
          if (event.position > cursor.confirmed) {
            state = "WAITING";
            break;
          }
          next = event.position;
          if (event.invalidReason != null) {
            if (!invalid) invalidations++;
            invalid = true;
          } else {
            invalid = false;
            count++;
            if (next > cursor.resumeAfter && next <= cursor.resumeThrough) recovered++;
          }
        }
        subscriptions.add(new Subscription(cursor.id, cursor.mode, Long.toString(cursor.startAfter),
            Long.toString(cursor.confirmed), Long.toString(next), state, count, recovered, invalidations));
      }
      var end = last();
      return new View(bindingRevision, Long.toString(epoch), Long.toString(sequence), observedAt,
          Long.toString(end.position), end.eventId, end.sampleTime, end.value, end.invalidReason, end.cause, subscriptions);
    }
  }

  public record Subscription(String id, Mode mode, String startAfter, String confirmed, String verifiedThrough,
                             String state, int count, int recovered, int invalidations) {}
  public record View(String bindingRevision, String epoch, String sequence, String observedAt, String position,
                     String eventId, String sampleTime, String value, String invalidReason, Key cause,
                     List<Subscription> subscriptions) {}
}
