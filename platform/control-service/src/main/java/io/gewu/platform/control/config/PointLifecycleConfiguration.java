package io.gewu.platform.control.config;

import io.gewu.platform.asset.*;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.control.persistence.PointRuleMapper;
import java.io.IOException;
import java.util.*;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.Revision;
import io.gewu.platform.control.client.HttpResultSink;
import io.gewu.platform.plan.ResultDelivery.Target;
import io.gewu.platform.servicehttp.ParallelReads;
import java.time.Duration;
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
// 只有显式指定旧控制宿主才能恢复会话、取数和提交。Worker 不可达时也不得启动旧驱动。
@ConditionalOnProperty(name="gewu.run-start.point-execution-owner", havingValue="control")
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
  ParallelReads pointChecks() {
    return new ParallelReads();
  }

  @Bean
  PointProtection pointProtection(HttpRunPreparationAuthority authority, AssetCatalog catalog,
                                  AssetManagement assets, RunStartCoordinator coordinator,
                                  Environment env, ParallelReads checks) {
    return new PointProtection(authority, catalog, assets, coordinator,
        () -> env.getProperty("gewu.run-start.point-worker-grant", ""), checks);
  }

  @Bean(initMethod="recover", destroyMethod="close")
  PointSessions pointSessions(PointProtection protection, Environment env) throws IOException {
    var credentials = RunStartConfiguration.properties(env.getRequiredProperty("gewu.kafka-source.credentials-file"));
    var topic = env.getRequiredProperty("gewu.kafka-source.topic");
    var source = new KafkaAcquisitionSource(RunStartConfiguration.broker(env, credentials), Set.of(topic));
    var sinks = new HashMap<Target, PartitionDelivery.Sink>();
    var runtime = RunStartConfiguration.properties(env.getRequiredProperty("gewu.run-start.runtime-file"));
    var bindings = env.getProperty("gewu.run-start.point-targets", "");
    if (!bindings.isBlank()) {
      for (var entry : bindings.split(",", -1)) {
        var parts = entry.split("/", 3);
        if (parts.length != 3) throw new IllegalArgumentException("POINT_TARGET_INVALID");
        var target = new Target(new Identity(parts[0]), new Revision(parts[1]));
        var token = ControlPersistence.required(runtime, "point.target." + parts[0] + "." + parts[1] + ".token");
        var sink = new HttpResultSink(target, parts[2], token, Duration.ofSeconds(5));
        if (sinks.putIfAbsent(target, sink) != null) throw new IllegalArgumentException("POINT_TARGET_DUPLICATE");
      }
    }
    return new PointSessions(db, tx, protection, source, topic, space, sinks,
        env.getProperty("gewu.run-start.point-batch-size", Integer.class, 16),
        env.getProperty("gewu.run-start.point-delivery-concurrency", Integer.class, 4),
        env.getProperty("gewu.run-start.point-delivery-queue-capacity", Integer.class, 32),
        env.getProperty("gewu.run-start.point-delivery-backlog-limit", Integer.class, 128));
  }

  @Bean
  PointLifecycle pointLifecycle(PointProtection protection, PointSessions sessions, Environment env) {
    return new PointLifecycle(db, tx, protection, sessions, space,
        env.getProperty("gewu.run-start.point-transfer-wait-millis", Long.class, 30000L));
  }

  @Bean(destroyMethod="shutdownNow")
  ScheduledExecutorService pointDriver(PointLifecycle lifecycle, PointSessions sessions) {
    var executor = Executors.newScheduledThreadPool(3);
    // 清理、串行取数和交付扫描各自推进。目标请求只占用有界交付池。
    schedule(executor, lifecycle::settle, 1000);
    schedule(executor, sessions::advance, 20);
    schedule(executor, sessions::dispatch, 20);
    return executor;
  }

  private void schedule(ScheduledExecutorService executor, Runnable task, long delayMillis) {
    executor.scheduleWithFixedDelay(() -> {
      try {
        task.run();
      } catch (RuntimeException unavailable) {
        LoggerFactory.getLogger(getClass()).warn("均温进度待重新核验 {}", unavailable.getClass().getSimpleName());
      }
    }, 1000, delayMillis, TimeUnit.MILLISECONDS);
  }
}
