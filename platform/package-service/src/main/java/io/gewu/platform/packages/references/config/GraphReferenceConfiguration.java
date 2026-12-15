package io.gewu.platform.packages.references.config;

import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.references.application.GraphReferenceService;
import io.gewu.platform.packages.references.domain.GraphReferenceStore;
import io.gewu.platform.packages.references.persistence.*;
import java.time.Clock;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 显式启用的服务装配；V015 由受控迁移执行，启动时不建表、不改变环境身份权限。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.graph-references.enabled", havingValue="true")
public class GraphReferenceConfiguration {
  public GraphReferenceConfiguration(Environment environment) {
    if (!environment.getProperty("gewu.t02.enabled", Boolean.class, false)
        || !environment.getProperty("gewu.t05.enabled", Boolean.class, false))
      throw new IllegalStateException("GRAPH_REFERENCES_REQUIRE_ADMISSION_AND_INSTALLATION");
  }
  @Bean GraphReferenceStore graphReferenceStore(DataSource source, SqlSessionFactory factory, Clock clock) {
    var sessions = new SqlSessionTemplate(factory);
    return new MyBatisGraphReferenceStore(sessions.getMapper(GraphReferenceMapper.class), sessions.getMapper(InstallationMapper.class),
        sessions.getMapper(AdmissionMapper.class), new TransactionTemplate(new DataSourceTransactionManager(source)), clock);
  }
  @Bean GraphReferenceService graphReferenceService(GraphReferenceStore store, Clock clock) {
    return new GraphReferenceService(store, clock);
  }
}
