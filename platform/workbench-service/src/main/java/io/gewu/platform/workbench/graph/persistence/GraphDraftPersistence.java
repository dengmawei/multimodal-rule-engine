package io.gewu.platform.workbench.graph.persistence;

import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 仅装配图 Mapper；不连接新环境、不创建表，迁移由受控独立步骤执行。 */
public final class GraphDraftPersistence {
  private GraphDraftPersistence() {}
  public static SqlSessionFactory sessions(DataSource source) throws Exception {
    var config = new org.apache.ibatis.session.Configuration();
    config.setMapUnderscoreToCamelCase(true); config.setArgNameBasedConstructorAutoMapping(true);
    var factory = new SqlSessionFactoryBean(); factory.setConfiguration(config); factory.setDataSource(source);
    factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/Graph*Mapper.xml"));
    return factory.getObject();
  }
}
