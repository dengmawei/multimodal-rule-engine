package io.gewu.platform.control.config;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.AcquisitionService;
import io.gewu.platform.control.application.PointSessions;
import io.gewu.platform.control.application.SourceObservation;
import io.gewu.platform.control.client.HttpWorkerPreparationClient;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Duration;
import io.gewu.platform.control.application.PointDependencyGuard;
import io.gewu.platform.control.application.CatalogSynchronization;
import io.gewu.platform.control.application.CatalogSynchronization.Route;
import io.gewu.platform.control.client.ControlJson;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.ingress.ExternalCatalog;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.json.DataStreamJsonCodec;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import tools.jackson.databind.JsonNode;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gewu.assets.enabled", havingValue = "true")
public class AcquisitionConfiguration {
  /** 资产模块在控制进程内独立装配，池不向运行控制事务暴露，关闭责任随容器释放。 */
  record AssetDatabase(HikariDataSource pool) implements AutoCloseable {
    @Override public void close() { pool.close(); }
  }

  @Bean(destroyMethod = "close")
  AssetDatabase assetDatabase(Environment env) throws IOException {
    var db = RunStartConfiguration.properties(env.getRequiredProperty("gewu.acquisition.database-file"));
    return new AssetDatabase(ControlPersistence.dataSource(db, "acquisition-catalog"));
  }

  @Bean
  AssetCatalog assetCatalog(AssetDatabase db) {
    return new AssetCatalog(db.pool());
  }

  @Bean
  PointDependencyGuard pointDependencyGuard(AssetManagement assets) {
    return new PointDependencyGuard(assets);
  }

  @Bean
  AssetManagement assetManagement(AssetCatalog catalog) {
    return catalog.management();
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
  AcquisitionService acquisitionService(Environment env, AssetCatalog catalog, Sources sources,
                                        HttpRunPreparationAuthority authority) throws IOException {
    // 登记目录和资产维护共用一个空间。无 Kafka 的部署只装配资产库，不读取来源凭据。
    var space = new Identity(env.getRequiredProperty("gewu.kafka-source.space-id"));
    if (!space.value().equals(env.getRequiredProperty("gewu.assets.space-id")))
      throw new IllegalArgumentException("ASSET_ACQUISITION_SPACE_MISMATCH");

    var credentials = RunStartConfiguration.properties(env.getRequiredProperty("gewu.kafka-source.credentials-file"));
    var broker = RunStartConfiguration.broker(env, credentials);
    if (broker.getProperty("bootstrap.servers").isBlank()) throw new IllegalArgumentException("BROKER_REQUIRED");

    var topics = new HashSet<String>();
    topics.add(env.getRequiredProperty("gewu.kafka-source.topic"));
    var extra = env.getProperty("gewu.acquisition.additional-topics", "");
    if (!extra.isBlank()) Arrays.stream(extra.split(",", -1)).map(String::trim).forEach(topics::add);

    if (!topics.containsAll(sources.routes().keySet())) throw new IllegalArgumentException("UNAUTHORIZED_TOPIC");
    var external = sources.routes().values().stream().filter(route -> route.peer() != null)
        .map(Route::topic).collect(Collectors.toSet());
    return new AcquisitionService(space, authority::authorizeAcquisition,
        new KafkaAcquisitionSource(broker, topics), catalog, external);
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
  SourceObservation sourceObservation(Environment env, ObjectProvider<PointSessions> sessions) throws IOException {
    var local = sessions.getIfAvailable();
    var owner = env.getRequiredProperty("gewu.acquisition.backup-worker-id");
    if (owner.isBlank()) return new SourceObservation(local == null ? (s, i) -> null : local::lastReceived, "", null);
    if (!env.getRequiredProperty("gewu.run-start.worker-enabled", Boolean.class))
      throw new IllegalArgumentException("BACKUP_WORKER_REQUIRED");

    // 仅在部署方确认整个采集空间由该固定 Worker 独占备份时启用。短超时不影响运行命令的预算。
    var settings = RunStartConfiguration.properties(env.getRequiredProperty("gewu.run-start.runtime-file"));
    var client = new HttpWorkerPreparationClient(ControlPersistence.required(settings, "worker.origin"),
        ControlPersistence.required(settings, "worker.token"), Duration.ofSeconds(2));
    return new SourceObservation(local == null ? (s, i) -> null : local::lastReceived,
        new Identity(owner).value(), client::backup);
  }

  record Sources(Map<String, Route> routes, String credentialsFile) {}

  @Bean
  @ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
  Sources catalogSources(Environment env) {
    var space = new Identity(env.getRequiredProperty("gewu.kafka-source.space-id"));
    var file = env.getRequiredProperty("gewu.acquisition.catalog-credentials-file");
    var config = env.getRequiredProperty("gewu.acquisition.catalog-sources");
    var items = ControlJson.read(config.getBytes(StandardCharsets.UTF_8), JsonNode.class);
    if (!items.isArray()) throw new IllegalArgumentException("INVALID_CATALOG_SOURCES");

    var routes = new HashMap<String, Route>();
    var instances = new HashSet<Identity>();
    var codec = new DataStreamJsonCodec();
    for (var item : items) {
      if (!item.isObject() || item.size() != 4 || !item.path("scheduled").isBoolean())
        throw new IllegalArgumentException("INVALID_CATALOG_SOURCE");
      var topic = ControlJson.text(item, "topic");
      var stream = codec.readStream(ControlJson.write(item.get("stream")));
      var origin = ControlJson.text(item, "origin");
      var peer = origin.isEmpty() ? null : new ExternalCatalog(URI.create(origin));
      boolean scheduled = item.get("scheduled").booleanValue();
      if (!space.equals(stream.ref().spaceId()) || stream.fields().size() > 32
          || !instances.add(stream.ref().sourceInstanceId()) || routes.containsKey(topic)
          || (peer == null && scheduled) || (peer != null && file.isBlank()))
        throw new IllegalArgumentException("INVALID_CATALOG_SOURCE");
      routes.put(topic, new Route(topic, stream, peer, scheduled));
    }
    return new Sources(Map.copyOf(routes), file);
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
  CatalogSynchronization catalogSynchronization(AcquisitionService service, AssetCatalog catalog, Sources sources) {
    return new CatalogSynchronization(service, catalog.synchronization(), sources.routes(), () -> {
      try {
        return RunStartConfiguration.properties(sources.credentialsFile());
      } catch (IOException unavailable) {
        throw new SecurityException();
      }
    });
  }

  @Bean(destroyMethod = "shutdownNow")
  @ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
  ScheduledExecutorService catalogPreviews(Environment env, CatalogSynchronization service, Sources sources) {
    long seconds = Long.parseLong(env.getRequiredProperty("gewu.acquisition.catalog-interval-seconds"));
    if (seconds < 30 || seconds > 86400) throw new IllegalArgumentException("INVALID_CATALOG_INTERVAL");
    var executor = Executors.newSingleThreadScheduledExecutor(task -> new Thread(task, "catalog-previews"));
    if (sources.routes().values().stream().anyMatch(Route::scheduled))
      executor.scheduleWithFixedDelay(service::poll, seconds, seconds, TimeUnit.SECONDS);
    return executor;
  }
}
