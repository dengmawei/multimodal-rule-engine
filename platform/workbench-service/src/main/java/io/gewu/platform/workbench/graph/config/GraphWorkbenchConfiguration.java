package io.gewu.platform.workbench.graph.config;

import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.graph.application.*;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.client.HttpPackagePlanningClient;
import io.gewu.platform.workbench.graph.client.HttpPointSnapshots;
import io.gewu.platform.servicehttp.ServiceEndpoint;
import io.gewu.platform.servicehttp.ParallelReads;
import io.gewu.platform.workbench.graph.domain.GraphDraftStore;
import io.gewu.platform.workbench.graph.domain.GraphSaveStore;
import io.gewu.platform.workbench.graph.persistence.*;
import io.gewu.platform.workbench.persistence.WorkbenchDataSources;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 工作台图保存使用自己的数据源与事务装配，包服务责任仅经委托 HTTP 访问。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gewu.graph-saves.enabled", havingValue = "true")
public class GraphWorkbenchConfiguration {
  private final Properties connections;
  private final Properties proxy;
  private final String actor;
  private final Duration timeout;

  public GraphWorkbenchConfiguration(Environment env) throws IOException {
    if (!Arrays.asList(env.getActiveProfiles()).contains("t02-isolated-test"))
      throw new IllegalStateException("GRAPH_SAVE_REQUIRES_ISOLATED_TEST_PROFILE");
    var settings = read(env.getRequiredProperty("gewu.graph-saves.runtime-file"));
    connections = read(required(settings,"connections.file"));
    proxy = read(env.getRequiredProperty("gewu.t02.proxy-file"));
    PackageServiceLocator.applyOverrides(proxy, env);
    actor = required(settings,"service.actor");
    timeout = Duration.ofMillis(Integer.parseInt(settings.getProperty("request.timeout-millis","5000")));
  }

  @Bean(destroyMethod = "close")
  DataSource graphSaveDataSource() { return WorkbenchDataSources.create(connections,"workbench-graph-save"); }

  @Bean
  SqlSessionTemplate graphSaveSessions(@Qualifier("graphSaveDataSource") DataSource source) throws Exception {
    return new SqlSessionTemplate(GraphDraftPersistence.sessions(source));
  }
  @Bean
  MyBatisGraphDraftStore graphDraftStore(@Qualifier("graphSaveDataSource") DataSource source, SqlSessionTemplate graphSaveSessions) {
    return new MyBatisGraphDraftStore(graphSaveSessions.getMapper(GraphDraftMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)),Clock.systemUTC());
  }
  @Bean
  GraphSaveStore graphSaveStore(@Qualifier("graphSaveDataSource") DataSource source, SqlSessionTemplate graphSaveSessions) {
    return new MyBatisGraphSaveStore(graphSaveSessions.getMapper(GraphSaveMapper.class),
        graphSaveSessions.getMapper(GraphDraftMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)),Clock.systemUTC());
  }
  @Bean
  HttpPackageGraphClient packageGraphClient(ObjectProvider<DiscoveryClient> discovery,
      ObjectProvider<LoadBalancerClient> loadBalancer) {
    return new HttpPackageGraphClient(new PackageServiceLocator(proxy, discovery.getIfAvailable(), loadBalancer.getIfAvailable()),
        actor,required(proxy,"service-bearer"),timeout);
  }
  @Bean
  @ConditionalOnProperty(name="gewu.debug-sessions.enabled", havingValue="true")
  DebugSessions debugSessions(HttpPackageGraphClient permissions, GraphDraftStore drafts,
      SqlSessionTemplate graphSaveSessions, @Qualifier("graphSaveDataSource") DataSource source,
      ObjectProvider<LoadBalancerClient> balancer, Environment env,ObjectProvider<NodeSamplePlanning> nodePlanner) {
    var endpoint = io.gewu.platform.servicehttp.ServiceEndpoint.configured(
        env.getProperty("gewu.debug-sessions.control-origin"), env.getProperty("gewu.debug-sessions.control-service-id"),
        balancer.getIfAvailable());
    var client = new io.gewu.platform.workbench.graph.client.HttpDebugControl(endpoint,
        env.getRequiredProperty("gewu.debug-sessions.service-token"),
        Duration.ofMillis(env.getRequiredProperty("gewu.debug-sessions.timeout-millis", Long.class)));
    return new DebugSessions(permissions, drafts, graphSaveSessions.getMapper(GraphDebugSessionMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), Clock.systemUTC(), client,
        env.getRequiredProperty("gewu.debug-sessions.active-per-space", Integer.class), nodePlanner::getIfAvailable,
        env.getRequiredProperty("gewu.debug-sessions.unused-ttl-seconds", Integer.class));
  }

  @Bean
  GraphSaveCoordinator graphSaveCoordinator(GraphSaveStore store, PackageGraphClient packages) {
    return new GraphSaveCoordinator(store,packages,Clock.systemUTC());
  }

  @Bean
  ParallelReads graphChecks() {
    return new ParallelReads();
  }

  @Bean
  GraphRunPreparation graphRunPreparation(GraphDraftStore drafts, GraphSaveStore saves,
                                          PackageGraphClient packages, ParallelReads checks) {
    return new GraphRunPreparation(drafts, saves, packages, checks);
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-planning.enabled", havingValue = "true")
  HttpPackagePlanningClient graphNodePlanningClient(ObjectProvider<DiscoveryClient> discovery,
      ObjectProvider<LoadBalancerClient> loadBalancer, Environment env) {
    var callTimeout = env.getProperty("gewu.graph-planning.request-timeout-millis", Long.class, 25_000L);
    return new HttpPackagePlanningClient(new PackageServiceLocator(proxy, discovery.getIfAvailable(), loadBalancer.getIfAvailable()),
        required(proxy, "service-bearer"), Duration.ofMillis(callTimeout));
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-planning.enabled", havingValue = "true")
  GraphSemanticAnalyzer graphSemanticAnalyzer() { return new GraphSemanticAnalyzer(); }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-planning.enabled", havingValue = "true")
  StagePlanner stagePlanner() { return new StagePlanner(); }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-workbench.enabled", havingValue = "true")
  ScenarioWindowSource windowSources(GraphSaveCoordinator permissions, Environment env) {
    return new WindowSourceDirectory(permissions,
        () -> env.getProperty("gewu.graph-workbench.window-source-grants", "[]"),
        () -> env.getProperty("gewu.graph-workbench.alarm-source-grants", "[]"),
        () -> env.getProperty("gewu.graph-workbench.meter-source-grants", "[]"),
        () -> env.getProperty("gewu.graph-workbench.power-source-grants", "[]"));
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-workbench.enabled", havingValue = "true")
  GraphWorkbenchService graphWorkbenchService(GraphDraftStore drafts,GraphSaveStore intents,GraphSaveCoordinator coordinator,
      HttpPackagePlanningClient client,GraphSemanticAnalyzer analyzer,StagePlanner planner,Environment env, ScenarioService scenarios,
      ObjectProvider<LoadBalancerClient> balancer, Optional<ScenarioWindowSource> sources,
      GraphRunPreparation preparation) throws IOException {
    var path = Path.of(env.getRequiredProperty("gewu.graph-workbench.profile-file"));
    if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path) > GraphDocuments.MAX_BYTES)
      throw new IOException("GRAPH_PLANNING_PROFILE_REQUIRED");
    byte[] bytes;
    try (var stream = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
      bytes = stream.readNBytes(GraphDocuments.MAX_BYTES + 1);
    }
    var raw = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
    var settings = GraphDocuments.decode(raw,GraphPlanningProfile.Settings.class);
    var budget = Duration.ofMillis(env.getProperty("gewu.graph-workbench.planning-budget-millis",Long.class,30_000L));
    var service = env.getProperty("gewu.graph-workbench.asset-service-id", "");
    GraphPointBindings.Reader reader = service.isBlank() ? (bearer, ref, remaining) -> null
        : new HttpPointSnapshots(ServiceEndpoint.configured(null, service, balancer.getIfAvailable()), timeout);
    var profile = new GraphPlanningProfile(settings);
    return new GraphWorkbenchService(drafts, intents, coordinator, client, analyzer, planner,
        profile, budget, new GraphPointBindings(reader,
            () -> env.getProperty("gewu.graph-workbench.result-target-grants", ""),
            () -> env.getProperty("gewu.graph-workbench.output-targets", "[]"), profile.samplingReferences()), scenarios,
        () -> env.getProperty("gewu.graph-workbench.scenario-time-grants", "[]"), sources,
        new SamplingPublication(() -> env.getProperty("gewu.graph-workbench.sampling-publications", "[]"),
            preparation),
        new WindowPublication(() -> env.getProperty("gewu.graph-workbench.window-publications", "[]"),
            () -> env.getProperty("gewu.graph-workbench.alarm-publications", "[]"),
            () -> env.getProperty("gewu.graph-workbench.meter-publications", "[]"),
            () -> env.getProperty("gewu.graph-workbench.power-publications", "[]"),
            preparation));
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-workbench.enabled", havingValue = "true")
  ScenarioService scenarioService(GraphSaveCoordinator permissions, MyBatisGraphDraftStore drafts,
                                  SqlSessionTemplate graphSaveSessions, HttpPackageGraphClient packages,
                                  @Qualifier("graphSaveDataSource") DataSource source) {
    return new ScenarioService(permissions, packages, drafts, graphSaveSessions.getMapper(GraphDraftMapper.class),
        graphSaveSessions.getMapper(GraphScenarioMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), Clock.systemUTC());
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.sampling-trial.enabled", havingValue = "true")
  SamplingTrials samplingTrials(HttpPackageGraphClient permissions, GraphRunPreparation preparation,
      GraphWorkbenchService workbench, Environment env, ObjectProvider<LoadBalancerClient> balancer) {
    var control = ServiceEndpoint.configured(null, env.getRequiredProperty("gewu.graph-workbench.asset-service-id"),
        balancer.getIfAvailable());
    var worker = ServiceEndpoint.configured(null, env.getRequiredProperty("gewu.sampling-trial.worker-service-id"),
        balancer.getIfAvailable());
    var gateway = new io.gewu.platform.workbench.graph.client.HttpSamplingTrials(control, worker,
        env.getRequiredProperty("gewu.sampling-trial.service-token"), timeout);
    return new SamplingTrials(permissions, preparation, workbench, gateway, Clock.systemUTC());
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.graph-workbench.enabled", havingValue = "true")
  PointTrials pointTrials(HttpPackageGraphClient permissions, GraphRunPreparation preparation,
                         GraphWorkbenchService workbench, ScenarioService scenarios) {
    return new PointTrials(permissions, preparation, workbench, Clock.systemUTC(), scenarios::recordTrial);
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  @ConditionalOnProperty(name = "gewu.graph-saves.recovery-enabled", havingValue = "true")
  GraphSaveRecoveryPump graphSaveRecoveryPump(GraphSaveStore store, GraphSaveCoordinator coordinator,
      PackageGraphClient packages, Environment env) {
    var page = env.getProperty("gewu.graph-saves.recovery-page-size",Integer.class,8);
    var delay = env.getProperty("gewu.graph-saves.recovery-delay-millis",Long.class,5000L);
    return new GraphSaveRecoveryPump(new GraphSaveRecovery(store,coordinator,packages.serviceActor(),page),delay);
  }

  private static Properties read(String file) throws IOException {
    if (file.isBlank()) throw new IOException("GRAPH_SAVE_PRIVATE_CONFIGURATION_REQUIRED");
    Path path = Path.of(file);
    if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("GRAPH_SAVE_PRIVATE_CONFIGURATION_REQUIRED");
    byte[] bytes;
    try (var stream = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) { bytes = stream.readNBytes(65537); }
    if (bytes.length > 65536) throw new IOException("GRAPH_SAVE_PRIVATE_CONFIGURATION_LIMIT");
    var properties = new Properties();
    try (var reader = new InputStreamReader(new ByteArrayInputStream(bytes),StandardCharsets.UTF_8)) { properties.load(reader); }
    return properties;
  }
  private static String required(Properties properties,String key) {
    String value = properties.getProperty(key);
    if (value == null || value.isBlank()) throw new IllegalArgumentException("MISSING_GRAPH_SAVE_CONFIGURATION");
    return value;
  }
}
