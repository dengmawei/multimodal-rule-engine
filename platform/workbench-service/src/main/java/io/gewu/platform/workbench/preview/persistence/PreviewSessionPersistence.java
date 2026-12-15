package io.gewu.platform.workbench.preview.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.workbench.persistence.WorkbenchDataSources;
import java.util.Properties;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** Workbench local persistence adapter. Does not install or migrate any schema. */
public final class PreviewSessionPersistence {
  private PreviewSessionPersistence() {}
  public static HikariDataSource dataSource(Properties properties) {
    return WorkbenchDataSources.create(properties,"workbench-preview");
  }
  public static SqlSessionFactory sessions(javax.sql.DataSource source) throws Exception {
    var config = new org.apache.ibatis.session.Configuration();
    config.setMapUnderscoreToCamelCase(true); config.setArgNameBasedConstructorAutoMapping(true);
    var factory = new SqlSessionFactoryBean(); factory.setConfiguration(config); factory.setDataSource(source);
    factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/PreviewSession*Mapper.xml"));
    return factory.getObject();
  }
}
