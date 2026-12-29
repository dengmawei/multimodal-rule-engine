package io.gewu.platform.control.config;

import io.gewu.platform.servicehttp.ServiceEndpoint;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import io.gewu.platform.control.application.*;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.client.HttpRunAuditTarget;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.client.HttpWorkerPreparationClient;
import io.gewu.platform.control.client.HttpSampleReceiptSink;
import io.gewu.platform.control.domain.RunStartStore;
import io.gewu.platform.control.domain.InputProgress;
import io.gewu.platform.control.domain.SampleExecution;
import io.gewu.platform.control.domain.SampleResultPolicy;
import io.gewu.platform.control.application.DiagnosticCapture;
import io.gewu.platform.control.domain.StageExchange;
import io.gewu.platform.control.persistence.MyBatisRunStartStore;
import io.gewu.platform.control.persistence.MyBatisRunAuditProjection;
import io.gewu.platform.control.persistence.RunStartMapper;
import io.gewu.platform.control.persistence.KafkaIngressMapper;
import io.gewu.platform.control.persistence.TimeInputMapper;
import io.gewu.platform.control.persistence.TimeExecutionMapper;
import io.gewu.platform.control.persistence.StageExchangeMapper;
import io.gewu.platform.control.persistence.TimeDeliveryMapper;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.plan.SamplePlanAdmission;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 当前适配隔离测试身份。数据库和两个内部服务的配置由外置静态文件提供。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="gewu.run-start.enabled", havingValue="true")
public class RunStartConfiguration {
  private final Properties settings;

  public RunStartConfiguration(Environment environment) throws IOException {
    if (!Arrays.asList(environment.getActiveProfiles()).contains("t02-isolated-test"))
      throw new IllegalStateException("RUN_START_REQUIRES_ISOLATED_TEST_PROFILE");
    settings = properties(environment.getRequiredProperty("gewu.run-start.runtime-file"));
  }

  @Bean(destroyMethod="close")
  DataSource controlDataSource() throws IOException {
    return ControlPersistence.dataSource(properties(required("connections.file")));
  }

  @Bean
  SqlSessionTemplate controlSqlSession(DataSource controlDataSource) throws Exception {
    return new SqlSessionTemplate(ControlPersistence.sessions(controlDataSource));
  }

  @Bean
  RunStartMapper runStartMapper(SqlSessionTemplate controlSqlSession) {
    return controlSqlSession.getMapper(RunStartMapper.class);
  }

  @Bean
  RunStartStore runStartStore(DataSource controlDataSource, RunStartMapper mapper, SqlSessionTemplate controlSqlSession,
      ObjectProvider<SampleReceiptSink> receipts, Environment environment) {
    var sink=receipts.getIfAvailable();
    long permitMillis=environment.getProperty("gewu.run-start.sample-commit-permit-millis",
        Long.class,SampleExecution.DEFAULT_COMMIT_PERMIT_MILLIS);
    int captureMaxEffects=environment.getProperty("gewu.run-start.sample-capture-max-effects",
        Integer.class,SampleExecution.MAX_CAPTURE_EFFECTS);
    var timeInput = environment.getProperty("gewu.time-input.enabled", Boolean.class, false)
        ? controlSqlSession.getMapper(TimeInputMapper.class) : null;
    var timeFrames = environment.getProperty("gewu.time-execution.enabled", Boolean.class, false)
        ? controlSqlSession.getMapper(TimeExecutionMapper.class) : null;
    if (timeFrames != null && timeInput == null) throw new IllegalStateException("TIME_EXECUTION_REQUIRES_TIME_INPUT");
    var timeDelivery = timeFrames == null ? null : controlSqlSession.getMapper(TimeDeliveryMapper.class);
    var exchange = timeFrames == null ? null : controlSqlSession.getMapper(StageExchangeMapper.class);
    int exchangeLife = environment.getProperty("gewu.time-execution.stage-exchange-lifetime-positions",
        Integer.class, StageExchange.MAX_RETAINED_RECORDS);
    boolean async = environment.getProperty("gewu.strict-async.enabled",Boolean.class,false);
    var limits = new io.gewu.platform.control.domain.StrictAsync.Limits(
        environment.getProperty("gewu.strict-async.retained-inputs",Integer.class,128),
        environment.getProperty("gewu.strict-async.timeout-millis",Long.class,60000L),
        environment.getProperty("gewu.strict-async.attempt-millis",Long.class,10000L),
        environment.getProperty("gewu.strict-async.max-attempts",Integer.class,3));
    return new MyBatisRunStartStore(mapper, new TransactionTemplate(new DataSourceTransactionManager(controlDataSource)),
        Clock.systemUTC(), sink == null ? null : sink.target(), permitMillis, captureMaxEffects, timeInput, timeFrames,
        timeDelivery, exchange, exchangeLife,
        async ? controlSqlSession.getMapper(io.gewu.platform.control.persistence.StrictAsyncMapper.class) : null,
        async ? controlSqlSession.getMapper(io.gewu.platform.control.persistence.StrictAsyncTimerMapper.class) : null,
        limits, async ? controlSqlSession.getMapper(TimeExecutionMapper.class) : timeFrames,
        async ? controlSqlSession.getMapper(io.gewu.platform.control.persistence.StrictAsyncDispatchMapper.class) : null,
        environment.getProperty("gewu.strict-async.dispatch-group","control-service"),
        environment.getProperty("gewu.stage-placement.enabled", Boolean.class, false),
        environment.getProperty("gewu.kafka-source.enabled", Boolean.class, false)
            ? controlSqlSession.getMapper(KafkaIngressMapper.class) : null);
  }

  @Bean(destroyMethod="close")
  @ConditionalOnProperty(name={"gewu.strict-async.enabled","gewu.strict-async.auto-advance"},havingValue="true")
  StrictAsyncDispatcher strictAsyncDispatcher(RunStartStore store,RunStartCoordinator coordinator,Environment env) {
    return new StrictAsyncDispatcher(store,coordinator,required("service.actor"),
        env.getProperty("gewu.strict-async.parallel-attempts",Integer.class,4));
  }

  @Bean(destroyMethod="shutdownNow")
  @ConditionalOnProperty(name="gewu.run-start.audit-projection-enabled",havingValue="true")
  ScheduledExecutorService runAuditProjection(RunStartMapper mapper) {
    var target=new HttpRunAuditTarget(required("audit.projection.origin"),required("audit.projection.token"),
        Duration.ofMillis(Long.parseLong(settings.getProperty("audit.projection.timeout-millis","2000"))));
    String boundSpace=settings.getProperty("audit.projection.space-id","").trim();
    var space=boundSpace.isEmpty() ? null : new Identity(boundSpace);
    var projector=new RunAuditProjector(new MyBatisRunAuditProjection(mapper,space),target,
        Integer.parseInt(settings.getProperty("audit.projection.batch-size","16")),
        Duration.ofMillis(Long.parseLong(settings.getProperty("audit.projection.retry-millis","30000"))));
    long interval=Long.parseLong(settings.getProperty("audit.projection.poll-millis","1000"));
    if (interval<100 || interval>60_000) throw new IllegalArgumentException("AUDIT_PROJECTION_POLL_RANGE");
    var executor=Executors.newSingleThreadScheduledExecutor(task -> {
      var thread=new Thread(task,"run-audit-projection");
      thread.setDaemon(true);
      return thread;
    });
    var log=LoggerFactory.getLogger(RunStartConfiguration.class);
    executor.scheduleWithFixedDelay(() -> {
      try {
        var result=projector.deliver();
        if (result.deferred()>0) log.warn("RUN_AUDIT_PROJECTION_DEFERRED count={}",result.deferred());
      } catch (RuntimeException failure) {
        // 仅记录补投未完成，保护凭据和审计载荷。权威审计仍在原业务事务中。
        log.warn("RUN_AUDIT_PROJECTION_RETRY_PENDING");
      }
    },interval,interval,TimeUnit.MILLISECONDS);
    return executor;
  }

  @Bean
  @ConditionalOnProperty(name="gewu.run-start.delivery-enabled",havingValue="true")
  SampleReceiptSink sampleReceiptSink() {
    return new HttpSampleReceiptSink(required("delivery.origin"),required("delivery.target-id"),required("delivery.token"),
        Duration.ofMillis(Long.parseLong(settings.getProperty("delivery.timeout-millis","10000"))));
  }

  @Bean
  SampleDeliveryCoordinator sampleDeliveryCoordinator(RunStartStore store,RunPreparationAuthority authority,
      ObjectProvider<SampleReceiptSink> receipts) {
    return new SampleDeliveryCoordinator(store,authority,receipts.getIfAvailable());
  }

  @Bean
  TimeDeliveryCoordinator timeDeliveryCoordinator(RunStartStore store, RunPreparationAuthority authority,
      ObjectProvider<SampleReceiptSink> receipts) {
    var sink = receipts.getIfAvailable();
    return new TimeDeliveryCoordinator(store, authority, sink instanceof TimeReceiptSink timed ? timed : null);
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnProperty(name = "gewu.kafka-source.enabled", havingValue = "true")
  KafkaSourceRun kafkaSourceRun(Environment env, RunStartStore store, RunPreparationAuthority authority,
      RunStartCoordinator runtime, TimeDeliveryCoordinator delivery) throws IOException {
    if (!env.getProperty("gewu.time-execution.enabled", Boolean.class, false)) {
      throw new IllegalStateException("KAFKA_SOURCE_REQUIRES_TIME_EXECUTION");
    }
    String base = "gewu.kafka-source.";
    var credentials = properties(env.getRequiredProperty(base + "credentials-file"));
    var broker = broker(env, credentials);
    var offsets = Binder.get(env).bind(base + "initial-offsets", Bindable.mapOf(Integer.class, Long.class))
        .orElseGet(Map::of);
    Long begin = env.getProperty(base + "analysis-start-millis", Long.class);
    Long end = env.getProperty(base + "analysis-end-millis", Long.class);
    var range = begin == null && end == null ? null : new InputProgress.AnalysisRange(
        Objects.requireNonNull(begin, "KAFKA_SOURCE_RANGE_START_REQUIRED"),
        Objects.requireNonNull(end, "KAFKA_SOURCE_RANGE_END_REQUIRED"));
    var retention = env.getProperty(base + "continuous", Boolean.class, false)
        ? new InputProgress.ContinuousPolicy(env.getProperty(base + "segment-size", Integer.class, 64),
            env.getProperty(base + "retained-positions", Integer.class, 512))
        : null;
    var binding = new KafkaSourceRun.Binding(env.getRequiredProperty(base + "space-id"),
        env.getRequiredProperty(base + "run-request-id"), env.getRequiredProperty(base + "run-spec-fingerprint"),
        env.getRequiredProperty(base + "topic"), offsets, range, retention,
        env.getProperty(base + "max-source-keys", Integer.class, InputProgress.MAX_CONTINUOUS_KEYS),
        env.getProperty(base + "auto-compact-input", Boolean.class, false),
        env.getProperty(base + "auto-release-delivered-results", Boolean.class, false),
        env.getProperty(base + "finish-on-end", Boolean.class, false),
        env.getProperty(base + "frame-budget", Integer.class, 16),
        env.getProperty(base + "data-batch-size", Integer.class, 1));
    return new KafkaSourceRun(binding, broker, ControlPersistence.required(credentials, "source.bearer"),
        authority, store, runtime, delivery);
  }

  static Properties broker(Environment env, Properties credentials) {
    String base = "gewu.kafka-source.";
    var broker = new Properties();
    // 非敏感绑定来自 Spring/Nacos。Kafka 认证材料和受控测试账号留在仓库外。
    credentials.stringPropertyNames().stream()
        .filter(name -> name.startsWith("security.") || name.startsWith("sasl.") || name.startsWith("ssl."))
        .forEach(name -> broker.setProperty(name, credentials.getProperty(name)));
    broker.setProperty("bootstrap.servers", env.getRequiredProperty(base + "bootstrap-servers"));
    broker.setProperty("default.api.timeout.ms", "5000");
    broker.setProperty("request.timeout.ms", "3000");
    return broker;
  }

  @Bean
  PointRunObservations pointRunObservations(RunPreparationAuthority authority, ObjectProvider<PointSessions> sessions,
      ObjectProvider<SamplingLifecycle> sampling, ObjectProvider<ManagedSamplingObservations> managed,
      Environment environment) {
    var enabled = environment.getProperty("gewu.run-start.diagnostic-capture-enabled", Boolean.class, false);
    var captures = enabled ? new DiagnosticCapture(authority::authorizeSampleResults,
        SampleResultPolicy.parse(settings.getProperty("sample.result-fields", "")), System::nanoTime) : null;
    return new PointRunObservations(authority::authorizeObservation, sessions.getIfAvailable(),
        sampling.getIfAvailable(), captures, managed.getIfAvailable());
  }

  @Bean
  HttpRunPreparationAuthority runPreparationAuthority(Environment env, ObjectProvider<LoadBalancerClient> loadBalancer) {
    // 配置中心可以选择服务发现。明确配置服务名时，节点清单由 Nacos 提供。
    var workbench = upstream(env, "workbench", loadBalancer);
    var packages = upstream(env, "packages", loadBalancer);
    return new HttpRunPreparationAuthority(workbench, packages, required("service.actor"),
        required("workbench.token"), required("packages.token"),
        Duration.ofMillis(Long.parseLong(settings.getProperty("request.timeout-millis","10000"))));
  }

  @Bean
  @ConditionalOnProperty(name="gewu.run-start.sample-attempt-telemetry-enabled",havingValue="true")
  SampleAttemptTelemetry sampleAttemptTelemetry(Environment environment) {
    return new SampleAttemptTelemetry(environment.getProperty("gewu.run-start.sample-attempt-queue-capacity",Integer.class,128));
  }

  @Bean(destroyMethod="shutdownNow")
  @ConditionalOnProperty(name="gewu.run-start.sample-attempt-telemetry-enabled",havingValue="true")
  ScheduledExecutorService sampleAttemptTelemetryDispatch(SampleAttemptTelemetry telemetry,Environment environment) {
    int interval=environment.getProperty("gewu.run-start.sample-attempt-dispatch-interval-millis",Integer.class,1000);
    if(interval<100 || interval>60_000) throw new IllegalArgumentException("SAMPLE_ATTEMPT_DISPATCH_INTERVAL_RANGE");
    var executor=Executors.newSingleThreadScheduledExecutor(task->{
      var thread=new Thread(task,"sample-attempt-telemetry");
      thread.setDaemon(true);
      return thread;
    });
    var log=LoggerFactory.getLogger(SampleAttemptTelemetry.class);
    executor.scheduleWithFixedDelay(()->telemetry.drain(attempt->
        log.info("SAMPLE_ATTEMPT operation={} window={} kind={}",attempt.operationId(),attempt.windowId(),attempt.kind())),
        interval,interval,TimeUnit.MILLISECONDS);
    return executor;
  }

  @Bean
  @ConditionalOnProperty(name="gewu.assets.enabled", havingValue="true")
  PointAdmissionService pointAdmissionService(HttpRunPreparationAuthority authority,
      io.gewu.platform.asset.AssetManagement assets, Environment env) {
    return new PointAdmissionService(authority::authorizeAssets, assets, env.getRequiredProperty("gewu.assets.space-id"),
        () -> env.getProperty("gewu.run-start.point-worker-grant", ""));
  }

  @Bean
  RunStartCoordinator runStartCoordinator(RunStartStore store,RunPreparationAuthority authority,Environment environment,
      ObjectProvider<SampleAttemptTelemetry> telemetry, ObjectProvider<StageReplicaDriver> stageReplicas,
      ObjectProvider<PointAdmissionService> points) throws IOException {
    var profile = ControlJson.read(read(required("sample.profile-file")), SamplePlanAdmission.Profile.class);
    var worker = environment.getProperty("gewu.run-start.worker-enabled",Boolean.class,false)
        ? new HttpWorkerPreparationClient(required("worker.origin"),required("worker.token"),
            Duration.ofMillis(Long.parseLong(settings.getProperty("worker.timeout-millis","20000")))) : null;
    var results=SampleResultPolicy.parse(settings.getProperty("sample.result-fields",""));
    return new RunStartCoordinator(store, authority, profile, worker, telemetry.getIfAvailable(), results,
        environment.getProperty("gewu.time-execution.enabled", Boolean.class, false),
        environment.getProperty("gewu.time-execution.bounded-stages-enabled", Boolean.class, false),
        environment.getProperty("gewu.strict-async.enabled", Boolean.class, false), stageReplicas.getIfAvailable(), points.getIfAvailable());
  }

  @Bean
  @ConditionalOnProperty(name="gewu.stage-placement.enabled", havingValue="true")
  StageReplicaDriver stageReplicaDriver(RunStartStore store, Environment environment) {
    var origins = Binder.get(environment).bind("gewu.stage-placement.worker-origins",
        Bindable.mapOf(String.class, String.class)).orElse(Map.of());
    if (origins.isEmpty()) throw new IllegalArgumentException("STAGE_WORKER_ADDRESSES_REQUIRED");
    var clients = new HashMap<String, WorkerPreparationAuthority>();
    var timeout = Duration.ofMillis(Long.parseLong(settings.getProperty("worker.timeout-millis", "20000")));
    for (var entry : origins.entrySet()) {
      var workerId = new Identity(entry.getKey()).value();
      clients.put(workerId, new HttpWorkerPreparationClient(entry.getValue(), required("worker.token"), timeout));
    }
    return new StageReplicaDriver(store, clients);
  }

  @Bean
  @ConditionalOnProperty(name="gewu.debug-run.enabled",havingValue="true")
  DebugCommandDatabase debugCommandDatabase() throws Exception {
    return new DebugCommandDatabase(properties(required("connections.file")));
  }

  @Bean
  @ConditionalOnProperty(name="gewu.debug-run.enabled",havingValue="true")
  DebugSessionDriver debugSessionDriver(DebugCommandDatabase commands, SqlSessionTemplate controlSqlSession,
      RunStartCoordinator runs, RunStartStore store, Environment env, ObjectProvider<LoadBalancerClient> loadBalancer) {
    var authority = new HttpRunPreparationAuthority(upstream(env,"workbench",loadBalancer), upstream(env,"packages",loadBalancer),
        required("service.actor"), required("workbench.token"), required("packages.token"),
        Duration.ofMillis(Long.parseLong(settings.getProperty("request.timeout-millis","10000"))), true);
    return new DebugSessionDriver(controlSqlSession,
        commands, runs.withDebugAuthority(authority), authority, store,
        env.getProperty("gewu.debug-run.session-ttl-millis", Long.class, 3_600_000L),
        env.getProperty("gewu.debug-run.retirement-group","control-service"));
  }
  @Bean(destroyMethod="shutdownNow")
  @ConditionalOnProperty(name="gewu.debug-run.enabled",havingValue="true")
  ScheduledExecutorService retireExpiredDebugSessions(DebugSessionDriver driver) {
    String service = required("service.actor");
    var scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
      var thread = new Thread(r, "debug-session-retirement");
      thread.setDaemon(true);
      return thread;
    });
    scheduler.scheduleWithFixedDelay(() -> {
      try { driver.retireExpired(service); }
      catch (RuntimeException unavailable) { LoggerFactory.getLogger(DebugSessionDriver.class).warn("DEBUG_EXPIRY_CHECK_DEFERRED"); }
    }, 2, 2, TimeUnit.SECONDS);
    return scheduler;
  }

  private java.util.function.Supplier<java.net.URI> upstream(
      Environment env, String service, ObjectProvider<LoadBalancerClient> loadBalancer) {
    String serviceId = env.getProperty("gewu.run-start." + service + "-service-id", "");
    String origin = serviceId.isBlank() ? required(service + ".origin") : null;
    return ServiceEndpoint.configured(origin, serviceId, loadBalancer.getIfAvailable());
  }

  private String required(String key) { return ControlPersistence.required(settings,key); }

  static Properties properties(String file) throws IOException {
    var properties = new Properties();
    try (var reader = new InputStreamReader(new ByteArrayInputStream(read(file)),StandardCharsets.UTF_8)) {
      properties.load(reader);
    }
    return properties;
  }

  private static byte[] read(String file) throws IOException {
    if (file.isBlank()) throw new IOException("CONTROL_PRIVATE_CONFIGURATION_REQUIRED");
    var path = Path.of(file);
    if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("CONTROL_PRIVATE_CONFIGURATION_REQUIRED");
    try (var input = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
      var bytes = input.readNBytes(65537);
      if (bytes.length>65536) throw new IOException("CONTROL_PRIVATE_CONFIGURATION_LIMIT");
      return bytes;
    }
  }
}
