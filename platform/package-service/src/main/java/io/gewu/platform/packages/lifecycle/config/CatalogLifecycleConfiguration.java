package io.gewu.platform.packages.lifecycle.config;

import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.lifecycle.application.CatalogLifecycleService;
import io.gewu.platform.packages.lifecycle.domain.CatalogLifecycleStore;
import io.gewu.platform.packages.lifecycle.persistence.*;
import java.time.Clock;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt-in assembly only. V012 and preview tables must be provisioned explicitly. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.t08.enabled",havingValue="true")
public class CatalogLifecycleConfiguration {
  public CatalogLifecycleConfiguration(Environment environment){
    if(!environment.getProperty("gewu.t02.enabled",Boolean.class,false)||!environment.getProperty("gewu.t05.enabled",Boolean.class,false))
      throw new IllegalStateException("T08_REQUIRES_ADMISSION_AND_INSTALLATION");
  }
  @Bean CatalogLifecycleStore catalogLifecycleStore(DataSource source,SqlSessionFactory factory){
    var sessions=new SqlSessionTemplate(factory);
    return new MyBatisCatalogLifecycleStore(sessions.getMapper(CatalogLifecycleMapper.class),sessions.getMapper(InstallationMapper.class),
        sessions.getMapper(AdmissionMapper.class),new TransactionTemplate(new DataSourceTransactionManager(source)));
  }
  @Bean CatalogLifecycleService catalogLifecycleService(CatalogLifecycleStore store,Clock clock){return new CatalogLifecycleService(store,clock);}
}
