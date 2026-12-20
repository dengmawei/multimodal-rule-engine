package io.gewu.platform.control.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.Properties;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 控制面自行装配数据源和 Mapper。已审核的数据库迁移独立执行。 */
public final class ControlPersistence {
  private ControlPersistence() {}

  public static HikariDataSource dataSource(Properties properties) {
    return dataSource(properties, "run-control");
  }

  static HikariDataSource dataSource(Properties properties, String poolName) {
    var config = new HikariConfig();
    config.setJdbcUrl(required(properties, "jdbc.url"));
    config.setUsername(required(properties, "jdbc.username"));
    config.setPassword(required(properties, "jdbc.password"));
    config.setPoolName(poolName);
    config.setMaximumPoolSize(Integer.parseInt(properties.getProperty("jdbc.pool.maximum-size", "4")));
    config.setMinimumIdle(Integer.parseInt(properties.getProperty("jdbc.pool.minimum-idle", "0")));
    config.setConnectionTimeout(Long.parseLong(properties.getProperty("jdbc.pool.connection-timeout-millis", "10000")));
    config.setInitializationFailTimeout(-1);
    return new HikariDataSource(config);
  }

  public static SqlSessionFactory sessions(DataSource source) throws Exception {
    var settings = new org.apache.ibatis.session.Configuration();
    settings.setMapUnderscoreToCamelCase(true);
    settings.setArgNameBasedConstructorAutoMapping(true);
    var factory = new SqlSessionFactoryBean();
    factory.setConfiguration(settings);
    factory.setDataSource(source);
    factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/*Mapper.xml"));
    return factory.getObject();
  }

  static String required(Properties properties, String name) {
    String value = properties.getProperty(name);
    if (value == null || value.isBlank()) throw new IllegalArgumentException("CONTROL_CONFIGURATION_REQUIRED");
    return value;
  }
}
