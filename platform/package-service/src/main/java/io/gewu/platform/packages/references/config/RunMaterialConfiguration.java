package io.gewu.platform.packages.references.config;

import io.gewu.platform.packages.admission.domain.ObjectStore;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.loading.TrustedPluginPolicy;
import io.gewu.platform.packages.planning.PlanningReadStore.Owner;
import io.gewu.platform.packages.planning.persistence.*;
import io.gewu.platform.packages.references.application.RunMaterialReader;
import io.gewu.platform.packages.references.persistence.RunReferenceMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.run-materials.enabled",havingValue="true")
public class RunMaterialConfiguration {
  private final Path scratch;
  private final int capacity;

  public RunMaterialConfiguration(Environment environment) {
    if (!environment.getProperty("gewu.run-references.enabled",Boolean.class,false))
      throw new IllegalStateException("RUN_MATERIALS_REQUIRE_RUN_REFERENCES");
    String directory = environment.getRequiredProperty("gewu.run-materials.workspace");
    if (directory.isBlank()) throw new IllegalArgumentException("RUN_MATERIAL_WORKSPACE_REQUIRED");
    scratch = Path.of(directory);
    capacity = environment.getProperty("gewu.run-materials.capacity",Integer.class,2);
  }

  @Bean RunMaterialReader runMaterialReader(DataSource source, SqlSessionFactory sessions, ObjectStore objects,
      HostWorkspace host, TrustedPluginPolicy trust, InstallationCoordinator installer, Clock clock) throws IOException {
    var sql = new SqlSessionTemplate(sessions);
    var store = new MyBatisPlanningReadStore(sql.getMapper(PlanningReadMapper.class),sql.getMapper(AdmissionMapper.class),
        sql.getMapper(InstallationMapper.class),new TransactionTemplate(new DataSourceTransactionManager(source)),
        clock,installer.serviceActor());
    var process = ProcessHandle.current();
    var owner = new Owner(host.fingerprint().value(),process.pid(),process.info().startInstant().orElseThrow().toString());
    return new RunMaterialReader(store,sql.getMapper(RunReferenceMapper.class),objects,owner,trust,
        installer.binding().sdkDigest(),scratch,clock,capacity);
  }

  @Bean(destroyMethod="shutdown") ScheduledExecutorService runMaterialRecovery(RunMaterialReader reader) {
    var log = LoggerFactory.getLogger(RunMaterialConfiguration.class);
    var runner = Executors.newSingleThreadScheduledExecutor(task -> {
      var thread = new Thread(task,"run-material-recovery");
      thread.setDaemon(true);
      return thread;
    });
    runner.scheduleWithFixedDelay(() -> {
      try { reader.recoverClosed(); }
      catch (RuntimeException unavailable) { log.warn("RUN_MATERIAL_RECOVERY_PENDING"); }
    },1,1,TimeUnit.SECONDS);
    return runner;
  }
}
