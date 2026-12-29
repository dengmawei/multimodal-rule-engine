package io.gewu.platform.control.config;

import io.gewu.platform.control.application.ManagedRunLifecycle;
import io.gewu.platform.control.application.PartitionAuthority;
import io.gewu.platform.control.application.AlarmDispatch;
import io.gewu.platform.control.application.KafkaAlarmDeliverySource;
import io.gewu.platform.plan.SamplingChannel;
import io.gewu.platform.control.application.ManagedRunCommands;
import io.gewu.platform.control.application.ManagedRunHost;
import io.gewu.platform.control.application.ManagedSamplingObservations;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.application.RunStartCoordinator;
import io.gewu.platform.control.application.SamplingRuntimePlanner;
import io.gewu.platform.control.application.SamplingRuntimeSessions;
import io.gewu.platform.control.client.ControlJson;
import java.time.Clock;
import java.nio.charset.StandardCharsets;
import io.gewu.platform.control.persistence.RunTransferMapper;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只有正式宿主提供受信准入、冻结和恢复证明后才开放运行命令。不使用客户端自报的检查点。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="gewu.managed-runs.enabled", havingValue="true")
public class ManagedRunConfiguration {
  @Bean
  ManagedRunHost managedRunHost(Environment env) {
    return new ManagedRunHost(() -> ControlJson.read(env.getProperty("gewu.managed-runs.grants", "[]")
        .getBytes(StandardCharsets.UTF_8), ManagedRunHost.Policy[].class), Clock.systemUTC());
  }

  @Bean
  @ConditionalOnProperty(name="gewu.managed-runs.sampling-enabled", havingValue="true")
  ManagedSamplingObservations managedSamplingObservations(ManagedRunHost host, SqlSessionTemplate sql,
      org.springframework.beans.factory.ObjectProvider<SamplingRuntimeSessions> sessions) {
    return new ManagedSamplingObservations(host, sql.getMapper(RunTransferMapper.class), sessions::getObject);
  }

  @Bean
  ManagedRunCommands managedRunCommands(RunPreparationAuthority auth, ManagedRunHost host,
                                        ManagedRunLifecycle runs, SqlSessionTemplate sql,
                                        java.util.Optional<SamplingRuntimeSessions> sessions) {
    return new ManagedRunCommands(auth, host, runs, sql.getMapper(RunTransferMapper.class), Clock.systemUTC(),
        sessions.orElse(null));
  }

  @Bean
  @ConditionalOnProperty(name="gewu.managed-runs.sampling-enabled", havingValue="true")
  SamplingRuntimeSessions samplingRuntimeSessions(SamplingRuntimePlanner planner, RunStartCoordinator coordinator,
      ManagedRunHost host, ManagedRunLifecycle runs, PartitionAuthority partitions, Environment env,
      org.springframework.beans.factory.ObjectProvider<io.gewu.platform.control.application.PointRunObservations> observations,
      org.springframework.beans.factory.ObjectProvider<io.gewu.platform.control.application.SourceObservation> source)
      throws java.io.IOException {
    var settings = RunStartConfiguration.properties(env.getRequiredProperty("gewu.run-start.runtime-file"));
    return new SamplingRuntimeSessions(planner, coordinator.requireWorker(), host, runs, partitions,
        observations::getObject, source::getIfAvailable,
        io.gewu.platform.control.domain.SampleResultPolicy.parse(settings.getProperty("sample.result-fields", "")),
        () -> channels(env),
        () -> ControlJson.read(env.getProperty("gewu.managed-runs.event-cutoffs", "[]")
            .getBytes(StandardCharsets.UTF_8), io.gewu.platform.control.application.EventDispatch.Approval[].class),
        () -> approvals(env),
        () -> ControlJson.read(env.getProperty("gewu.managed-runs.meter-progress", "[]")
            .getBytes(StandardCharsets.UTF_8), io.gewu.platform.control.application.MeterDispatch.Approval[].class),
        () -> ControlJson.read(env.getProperty("gewu.managed-runs.power-channels", "[]")
            .getBytes(StandardCharsets.UTF_8), io.gewu.platform.control.application.PowerDispatch.Approval[].class));
  }

  @Bean
  @ConditionalOnProperty(name="gewu.managed-runs.sampling-enabled", havingValue="true")
  io.gewu.platform.control.api.RuntimeCallbackController.Credential runtimeCredential(Environment env)
      throws java.io.IOException {
    var settings = RunStartConfiguration.properties(env.getRequiredProperty("gewu.run-start.runtime-file"));
    return new io.gewu.platform.control.api.RuntimeCallbackController.Credential(
        ControlPersistence.required(settings, "worker.token"));
  }

  /** 清理可能等待在途网络调用，使用独立任务，不能阻塞父运行的撤销及超时处理。 */
  @Bean(destroyMethod="shutdownNow")
  @ConditionalOnProperty(name="gewu.managed-runs.sampling-enabled", havingValue="true")
  java.util.concurrent.ScheduledExecutorService samplingResourceExpiry(SamplingRuntimeSessions sessions) {
    var executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    executor.scheduleWithFixedDelay(sessions::reclaim, 5, 5, java.util.concurrent.TimeUnit.SECONDS);
    return executor;
  }

  @Bean
  PartitionAuthority partitionAuthority(ManagedRunLifecycle runs, SqlSessionTemplate sql, Environment env) {
    var settings = new KafkaAlarmDeliverySource.Settings(() -> alarmBroker(env),
        () -> channels(env), () -> approvals(env));
    return new PartitionAuthority(runs, sql.getMapper(RunTransferMapper.class), Clock.systemUTC(), settings);
  }

  private static SamplingChannel.Storage[] channels(Environment env) {
    return ControlJson.read(env.getProperty("gewu.managed-runs.sampling-channels", "[]")
        .getBytes(StandardCharsets.UTF_8), SamplingChannel.Storage[].class);
  }

  private static AlarmDispatch.Approval[] approvals(Environment env) {
    return ControlJson.read(env.getProperty("gewu.managed-runs.alarm-markers", "[]")
        .getBytes(StandardCharsets.UTF_8), AlarmDispatch.Approval[].class);
  }

  /** 只在受管告警读证时加载现有受信连接。不开启来源消费，不接受调用方指定地址。 */
  private static java.util.Properties alarmBroker(Environment env) {
    try {
      var credentials = RunStartConfiguration.properties(env.getRequiredProperty("gewu.kafka-source.credentials-file"));
      var broker = RunStartConfiguration.broker(env, credentials);
      if (broker.getProperty("bootstrap.servers").isBlank()) throw new IllegalStateException("BROKER_REQUIRED");
      return broker;
    } catch (java.io.IOException unavailable) {
      throw new IllegalStateException("ALARM_JOURNAL_UNAVAILABLE");
    }
  }

  @Bean
  ManagedRunLifecycle managedRunLifecycle(SqlSessionTemplate sql, DataSource source,
                                          ManagedRunLifecycle.AuthoritySource authority) {
    return new ManagedRunLifecycle(sql.getMapper(RunTransferMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), authority);
  }
}
