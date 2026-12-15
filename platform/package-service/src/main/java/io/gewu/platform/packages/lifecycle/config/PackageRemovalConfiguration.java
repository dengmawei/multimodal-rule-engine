package io.gewu.platform.packages.lifecycle.config;

import io.gewu.platform.packages.admission.domain.ObjectStore;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.lifecycle.application.*;
import io.gewu.platform.packages.lifecycle.domain.PackageRemovalStore;
import io.gewu.platform.packages.lifecycle.persistence.*;
import io.gewu.platform.packages.preview.domain.PreviewGrantStore;
import java.time.Clock;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 显式启用，数据库迁移由部署人员完成；不能通过启动应用偷偷创建表。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.package-removal.enabled",havingValue="true")
public class PackageRemovalConfiguration {
  public PackageRemovalConfiguration(Environment env){for(String key:new String[]{"gewu.t02.enabled","gewu.t05.enabled","gewu.t06.enabled","gewu.t08.enabled"})
    if(!env.getProperty(key,Boolean.class,false))throw new IllegalStateException("REMOVAL_REQUIRES_PACKAGE_LIFECYCLE_AND_PREVIEW");}
  @Bean PackageRemovalStore packageRemovalStore(DataSource source,SqlSessionFactory factory){
    var sessions=new SqlSessionTemplate(factory);return new MyBatisPackageRemovalStore(sessions.getMapper(PackageRemovalMapper.class),
        sessions.getMapper(InstallationMapper.class),sessions.getMapper(AdmissionMapper.class),new TransactionTemplate(new DataSourceTransactionManager(source)));
  }
  @Bean PackageRemovalCoordinator packageRemovalCoordinator(PackageRemovalStore store,PreviewGrantStore pages,ObjectStore objects){return new PackageRemovalCoordinator(store,pages,objects);}
  @Bean PackageRemovalService packageRemovalService(PackageRemovalStore store,Clock clock){return new PackageRemovalService(store,clock);}
  @Bean(initMethod="start",destroyMethod="close") PackageRemovalPump packageRemovalPump(PackageRemovalStore store,PackageRemovalCoordinator coordinator,Environment env){
    return new PackageRemovalPump(store,coordinator,env.getRequiredProperty("gewu.package-removal.scan-batch-size",Integer.class),env.getRequiredProperty("gewu.package-removal.scan-delay-millis",Long.class));
  }
}
