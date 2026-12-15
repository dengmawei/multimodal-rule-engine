package io.gewu.platform.packages.planning.config;

import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.ObjectStore;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.application.InstallationCoordinator;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.loading.*;
import io.gewu.platform.packages.planning.*;
import io.gewu.platform.packages.planning.persistence.*;
import io.gewu.platform.packages.validation.ValidationProfile;
import io.gewu.platform.verifier.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 规划读取与安装共享权威库、宿主身份和管理员许可；规划子进程使用独立制品。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gewu.package-planning.enabled", havingValue = "true")
public class PackagePlanningConfiguration {
  private final Properties runtime;
  private final int capacity;
  private final long recoveryDelay;

  public PackagePlanningConfiguration(Environment env) throws IOException {
    if (!env.getProperty("gewu.t02.enabled", Boolean.class, false)
        || !env.getProperty("gewu.t05.enabled", Boolean.class, false))
      throw new IllegalStateException("PLANNING_REQUIRES_PACKAGE_INSTALLATION");
    runtime = AdmissionConfiguration.load(Path.of(env.getRequiredProperty("gewu.package-planning.runtime-file")));
    capacity = env.getProperty("gewu.package-planning.read-capacity", Integer.class, 4);
    recoveryDelay = env.getProperty("gewu.package-planning.recovery-delay-millis", Long.class, 1000L);
    if (recoveryDelay < 100 || recoveryDelay > 60_000)
      throw new IllegalArgumentException("PLANNING_RECOVERY_DELAY_INVALID");
  }

  @Bean
  InstalledNodePlanner installedNodePlanner(DataSource ds, SqlSessionFactory sessions, ObjectStore objects,
      HostWorkspace host, TrustedPluginPolicy trust, Clock clock, InstallationCoordinator installation) throws IOException {
    var sql = new SqlSessionTemplate(sessions);
    var store = new MyBatisPlanningReadStore(sql.getMapper(PlanningReadMapper.class), sql.getMapper(AdmissionMapper.class),
        sql.getMapper(InstallationMapper.class), new TransactionTemplate(new DataSourceTransactionManager(ds)),
        clock, installation.serviceActor());
    var process = ProcessHandle.current();
    var owner = new PlanningReadStore.Owner(host.fingerprint().value(), process.pid(),
        process.info().startInstant().orElseThrow().toString());
    var layout = new RuntimeLayout(path("runtime.java"), path("runtime.verifier"), path("runtime.contracts"), path("runtime.sdk"));
    var runner = new PlanningProcess(layout, List.of(path("runtime.contract-json"),
        path("runtime.jackson-annotations"), path("runtime.jackson-core"), path("runtime.jackson-databind")));
    var profile = ValidationProfile.defaults();
    return new InstalledNodePlanner(store, objects, new PackageNodePlanner(profile, trust, runner, 100_000),
        profile, owner, clock, capacity);
  }

  @Bean(destroyMethod = "shutdown")
  ScheduledExecutorService planningReadRecovery(InstalledNodePlanner planner,
      ObjectProvider<PackagePlanningService> rpc) {
    var log = LoggerFactory.getLogger(PackagePlanningConfiguration.class);
    var recovery = Executors.newSingleThreadScheduledExecutor(task -> {
      var thread = new Thread(task, "package-planning-read-recovery");
      thread.setDaemon(true);
      return thread;
    });
    recovery.scheduleWithFixedDelay(() -> {
      try { rpc.ifAvailable(PackagePlanningService::recoverSessions); }
      catch (RuntimeException failure) { log.warn("PLANNING_SESSION_RECOVERY_FAILED"); }
      try { planner.recoverClosedReads(32); }
      catch (RuntimeException failure) {
        // DB 不可用时保留原读责任；日志只记状态，避免泄露连接及对象信息。
        log.warn("PLANNING_READ_RECOVERY_FAILED");
      }
    }, recoveryDelay, recoveryDelay, TimeUnit.MILLISECONDS);
    return recovery;
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.package-planning.rpc-enabled", havingValue = "true")
  PackagePlanningService packagePlanningService(InstalledNodePlanner planner, Clock clock, Environment env)
      throws IOException {
    return new PackagePlanningService(planner, Path.of(env.getRequiredProperty("gewu.package-planning.rpc-workspace")),
        clock, env.getProperty("gewu.package-planning.rpc-timeout-millis", Long.class, 20_000L), capacity);
  }

  private Path path(String key) { return Path.of(AdmissionConfiguration.required(runtime, key)); }
}
