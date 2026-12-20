package io.gewu.platform.control.config;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.control.application.AcquisitionService;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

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
  AssetManagement assetManagement(AssetCatalog catalog) {
    return catalog.management();
  }

  @Bean
  @ConditionalOnProperty(name = "gewu.acquisition.enabled", havingValue = "true")
  AcquisitionService acquisitionService(Environment env, AssetCatalog catalog,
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

    return new AcquisitionService(space, authority::authorizeAcquisition,
        new KafkaAcquisitionSource(broker, topics), catalog);
  }
}
