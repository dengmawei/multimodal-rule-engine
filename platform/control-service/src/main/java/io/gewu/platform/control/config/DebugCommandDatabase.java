package io.gewu.platform.control.config;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.control.persistence.DebugSessionMapper;
import java.util.Properties;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 命令排序独立持有连接。业务执行、超时收回和各类远程回执不占用同一池的全部连接。 */
public final class DebugCommandDatabase implements AutoCloseable {
  private final HikariDataSource data;
  public final DebugSessionMapper commands;
  public final TransactionTemplate serial;

  public DebugCommandDatabase(Properties settings) throws Exception {
    data = ControlPersistence.dataSource(settings);
    try {
      commands = new SqlSessionTemplate(ControlPersistence.sessions(data)).getMapper(DebugSessionMapper.class);
      var manager = new DataSourceTransactionManager(data);
      manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_ON_ACTUAL_TRANSACTION);
      serial = new TransactionTemplate(manager);
    } catch (Exception failure) {
      data.close();
      throw failure;
    }
  }
  @Override public void close() { data.close(); }
}
