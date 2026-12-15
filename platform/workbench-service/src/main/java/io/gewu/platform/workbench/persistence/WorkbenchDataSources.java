package io.gewu.platform.workbench.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.Properties;

/** 工作台模块按用途命名连接池，统一使用仓库外 JDBC 属性。 */
public final class WorkbenchDataSources {
  private WorkbenchDataSources() {}

  public static HikariDataSource create(Properties properties, String poolName) {
    var config = new HikariConfig();
    config.setJdbcUrl(required(properties,"jdbc.url"));
    config.setUsername(required(properties,"jdbc.username"));
    config.setPassword(required(properties,"jdbc.password"));
    config.setMaximumPoolSize(Integer.parseInt(properties.getProperty("jdbc.pool.maximum-size","4")));
    config.setMinimumIdle(Integer.parseInt(properties.getProperty("jdbc.pool.minimum-idle","0")));
    config.setConnectionTimeout(Long.parseLong(properties.getProperty("jdbc.pool.connection-timeout-millis","10000")));
    config.setInitializationFailTimeout(-1);
    config.setPoolName(poolName);
    return new HikariDataSource(config);
  }

  private static String required(Properties properties, String key) {
    String value = properties.getProperty(key);
    if (value == null || value.isBlank()) throw new IllegalArgumentException("MISSING_WORKBENCH_CONFIGURATION");
    return value;
  }
}
