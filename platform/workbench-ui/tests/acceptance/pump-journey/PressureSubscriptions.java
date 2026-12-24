package io.gewu.platform.asset;

import io.gewu.platform.asset.PointActivity.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** 只读联验。输入来自压差调度的 Kafka 回读，游标和故障窗口由本用例指定。 */
public final class PressureSubscriptions {
  private static final Instant START = Instant.parse("2026-12-22T02:00:00Z");

  /** 以生产者和订阅者各自回读的原文对账。仅核对同一绑定内的连续次序。 */
  public static View verify(String reader, List<String> produced, List<String> consumed) {
    if (produced.isEmpty() || !produced.equals(consumed)) throw new AssertionError("上下游点更新不一致");
    var events = new ArrayList<Event>();
    var mapper = JsonMapper.builder().build();
    for (String raw : produced) {
      var update = mapper.readTree(raw);
      var time = update.get("eventTime");
      var at = START.plusSeconds(time.get("epochSeconds").asLong()).plusNanos(time.get("nanoAdjustment").asLong());
      boolean invalid = update.get("kind").asString().equals("INVALIDATED");
      String value = invalid ? null : update.get("fields").get(reader.equals("V") ? "dp" : "mean").asString();
      events.add(new Event(events.size() + 1, update.get("updateId").asString().substring(7), at.toString(), value,
          invalid ? "UPSTREAM_EXPIRED" : null, invalid ? new PointProduction.Key("P061", "P061.dp") : null));
    }
    var cursor = new Cursor(reader, Mode.RESIDENT, 0, consumed.size(), 0, 0);
    var view = new Window("1", 7, 1, START.plusSeconds(20).toString(), events, List.of(cursor)).view();
    var sub = view.subscriptions().get(0);
    if (!sub.state().equals("CURRENT") || sub.count() != (reader.equals("V") ? 2 : 3)
        || sub.invalidations() != (reader.equals("V") ? 0 : 1)) throw new AssertionError("订阅计数异常");
    return view;
  }

  public static void main(String[] args) throws Exception {
    var events = new ArrayList<Event>();
    // 仅取单点已提交值，绝不能用 HTTP 投递或重试次数推进订阅位置。
    for (String line : Files.readAllLines(Path.of(args[0]))) {
      if (!line.startsWith("point,")) continue;
      var fields = line.split(",", -1);
      long second = Long.parseLong(fields[3]);
      events.add(new Event(events.size() + 1, fields[5], START.plusSeconds(second).toString(), fields[4], null, null));
    }
    var times = events.stream().map(e -> Instant.parse(e.sampleTime()).getEpochSecond() - START.getEpochSecond()).toList();
    var values = events.stream().map(Event::value).toList();
    if (!times.equals(List.of(1L, 3L, 4L, 6L, 8L)) || !values.equals(List.of("0.65", "0.8", "0.75", "0.75", "0.85"))) {
      throw new AssertionError("压差点时序不符");
    }

    // 首次启动在第七秒，恢复者从第一条之后补到第四条。缺位置 2 时，首次订阅无需读该位置。
    var cursors = List.of(new Cursor("resident", Mode.RESIDENT, 0, 5, 0, 0),
        new Cursor("first", Mode.FIRST, 4, 5, 0, 0),
        new Cursor("restored", Mode.RESTORED, 0, 5, 1, 4));
    var gap = new Window("3", 2, 1, START.plusSeconds(9).toString(),
        events.stream().filter(e -> e.position() != 2).toList(), cursors);
    var retention = new Window("3", 2, 2, START.plusSeconds(10).toString(), events.subList(3, 5), cursors);
    var full = new Window("3", 2, 3, START.plusSeconds(11).toString(), events, cursors);
    if (!retention.advances(gap) || !full.advances(retention) || full.advances(full)) {
      throw new AssertionError("观测窗口推进或重读异常");
    }
    var views = List.of(gap.view(), retention.view(), full.view());
    var states = List.of("GAP", "RETENTION", "CURRENT");
    for (int i = 0; i < views.size(); i++) {
      var readers = views.get(i).subscriptions();
      String expected = states.get(i);
      if (!readers.stream().map(Subscription::state).toList().equals(List.of(expected, "CURRENT", expected))) {
        throw new AssertionError("缺口影响范围错误");
      }
    }
    var recovered = full.view().subscriptions();
    if (!recovered.stream().map(Subscription::count).toList().equals(List.of(5, 1, 5))
        || recovered.get(2).recovered() != 3) throw new AssertionError("订阅或补读数错误");

    var mapper = JsonMapper.builder().build();
    Files.writeString(Path.of(args[1]), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(views) + "\n");
  }
}
