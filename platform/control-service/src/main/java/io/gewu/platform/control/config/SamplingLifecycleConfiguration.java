package io.gewu.platform.control.config;

import io.gewu.platform.asset.*;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.persistence.SamplingRuleMapper;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="gewu.run-start.point-execution-owner", havingValue="worker")
@ConditionalOnProperty(name="gewu.run-start.point-lifecycle-enabled", havingValue="true")
public class SamplingLifecycleConfiguration {
  @Bean
  SamplingRuntimePlanner samplingRuntimePlanner(SamplingLifecycle lifecycle, Environment env) {
    return new SamplingRuntimePlanner(lifecycle, () -> {
      var profile = env.getProperty("gewu.run-start.sampling-runtime-profile", "");
      return profile.isBlank() ? null : io.gewu.platform.control.client.ControlJson.read(
          profile.getBytes(java.nio.charset.StandardCharsets.UTF_8), SamplingRuntimePlanner.Profile.class);
    });
  }

  @Bean
  SamplingLifecycle samplingLifecycle(SqlSessionTemplate sql, DataSource source, Environment env,
      HttpRunPreparationAuthority authority, AssetCatalog catalog, AssetManagement assets,
      PointDependencyGuard guard, RunStartCoordinator coordinator) {
    var protection = new SamplingProtection(authority, catalog, assets, guard,
        () -> env.getProperty("gewu.run-start.point-worker-grant", ""));
    return new SamplingLifecycle(sql.getMapper(SamplingRuleMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), protection,
        coordinator.requireWorker(), env.getRequiredProperty("gewu.assets.space-id"),
        env.getProperty("gewu.run-start.sampling-partitions", Integer.class, 1));
  }

  @Bean(destroyMethod="shutdownNow")
  ScheduledExecutorService samplingCommandExpiry(SamplingLifecycle lifecycle) {
    var executor = Executors.newSingleThreadScheduledExecutor();
    executor.scheduleWithFixedDelay(() -> {
      try { lifecycle.expire(); }
      catch (RuntimeException unavailable) {
        LoggerFactory.getLogger(getClass()).warn("采样命令待核对 {}", unavailable.getClass().getSimpleName());
      }
    }, 5, 5, TimeUnit.SECONDS);
    return executor;
  }
}
