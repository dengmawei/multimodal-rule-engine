package io.gewu.platform.packages.references.config;

import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.references.application.RunReferenceService;
import io.gewu.platform.packages.references.domain.RunReferenceStore;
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

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.run-references.enabled",havingValue="true")
public class RunReferenceConfiguration {
  public RunReferenceConfiguration(Environment environment) {
    if (!environment.getProperty("gewu.t02.enabled",Boolean.class,false)
        || !environment.getProperty("gewu.t05.enabled",Boolean.class,false))
      throw new IllegalStateException("RUN_REFERENCES_REQUIRE_ADMISSION_AND_INSTALLATION");
  }

  @Bean RunReferenceStore runReferenceStore(DataSource source,SqlSessionFactory factory,Clock clock) {
    var sessions=new SqlSessionTemplate(factory);
    return new MyBatisRunReferenceStore(sessions.getMapper(RunReferenceMapper.class),sessions.getMapper(InstallationMapper.class),
        sessions.getMapper(AdmissionMapper.class),new TransactionTemplate(new DataSourceTransactionManager(source)),clock);
  }

  @Bean RunReferenceService runReferenceService(RunReferenceStore store,Clock clock) {
    return new RunReferenceService(store,clock);
  }
}
