package io.gewu.platform.control.application;

import io.gewu.platform.control.config.ControlPersistence;
import io.gewu.platform.control.persistence.RunTransferMapper;
import io.gewu.platform.control.persistence.RunTransferMapper.AlarmEntry;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 加载正式映射并展开批量参数，不连接数据库，也不把语句生成当成数据库执行成功。 */
class AlarmDeliveryMappingTest {
  @Test void oneTableUsesOrderedLocksAndOneStatementPerBatch() throws Exception {
    var source = mock(DataSource.class);
    var config = ControlPersistence.sessions(source).getConfiguration();
    var arguments = Map.of("partition", "part", "after", 0L, "limit", 128, "previous", 1L,
        "frame", "frame", "head", new AlarmEntry(0, null, null, "HEAD", 2, null, null, null, "head"),
        "entries", List.of(
            new AlarmEntry(1, "frame", 0, "COMMITTED", 2, 1L, "business1", "envelope1", "first"),
            new AlarmEntry(2, "frame", 1, "COMMITTED", 2, 2L, "business2", "envelope2", "second")));
    var sizes = Map.of("alarmHead", 1, "alarmDetails", 3, "insertAlarmEntries", 20,
        "decideAlarmEntries", 17, "replaceAlarmHead", 4);
    for (var name : sizes.keySet()) {
      var statement = config.getMappedStatement(RunTransferMapper.class.getName() + "." + name);
      var bound = statement.getBoundSql(arguments);
      var sql = bound.getSql().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
      assertEquals(2, sql.split("managed_alarm_delivery", -1).length, name);
      assertFalse(sql.contains(" join ") || sql.contains(";"), name);
      assertEquals(sizes.get(name).intValue(), bound.getParameterMappings().size(), name);
      if (name.startsWith("alarm")) {
        assertTrue(sql.endsWith("for update"));
        assertFalse(statement.isUseCache());
        if (name.equals("alarmDetails")) assertTrue(sql.contains("order by entry_no limit ?"));
      }
    }
    verify(source, never()).getConnection();
  }
}
