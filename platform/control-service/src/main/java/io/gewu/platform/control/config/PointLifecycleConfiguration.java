package io.gewu.platform.control.config;

import io.gewu.platform.asset.*;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.control.persistence.PointRuleMapper;
import java.io.IOException;
import java.util.Set;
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
@ConditionalOnProperty(name="gewu.run-start.point-lifecycle-enabled", havingValue="true")
public class PointLifecycleConfiguration {
  private final PointRuleMapper db;
  private final TransactionTemplate tx;
  private final String space;

  public PointLifecycleConfiguration(SqlSessionTemplate sql, DataSource source, Environment env) {
    db = sql.getMapper(PointRuleMapper.class);
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    space = env.getRequiredProperty("gewu.assets.space-id");
    if (!space.equals(env.getRequiredProperty("gewu.kafka-source.space-id"))) {
      throw new IllegalStateException("ASSET_ACQUISITION_SPACE_MISMATCH");
    }
  }

  @Bean
  PointProtection pointProtection(HttpRunPreparationAuthority authority, AssetCatalog catalog,
                                  AssetManagement assets, RunStartCoordinator coordinator, Environment env) {
    return new PointProtection(authority, catalog, assets, coordinator,
        () -> env.getProperty("gewu.run-start.point-worker-grant", ""));
  }

  @Bean(initMethod="recover")
  PointSessions pointSessions(PointProtection protection, Environment env) throws IOException {
    var credentials = RunStartConfiguration.properties(env.getRequiredProperty("gewu.kafka-source.credentials-file"));
    var topic = env.getRequiredProperty("gewu.kafka-source.topic");
    var source = new KafkaAcquisitionSource(RunStartConfiguration.broker(env, credentials), Set.of(topic));
    return new PointSessions(db, tx, protection, source, topic, space);
  }

  @Bean
  PointLifecycle pointLifecycle(PointProtection protection, PointSessions sessions) {
    return new PointLifecycle(db, tx, protection, sessions, space);
  }

  @Bean(destroyMethod="shutdownNow")
  ScheduledExecutorService pointDriver(PointLifecycle lifecycle, PointSessions sessions) {
    var executor = Executors.newScheduledThreadPool(2);
    for (Runnable task : new Runnable[]{lifecycle::settle, sessions::advance}) {
      executor.scheduleWithFixedDelay(() -> {
        try {
          task.run();
        } catch (RuntimeException unavailable) {
          LoggerFactory.getLogger(getClass()).warn("均温进度待重新核验 {}", unavailable.getClass().getSimpleName());
        }
      }, 1, 1, TimeUnit.SECONDS);
    }
    return executor;
  }
}
