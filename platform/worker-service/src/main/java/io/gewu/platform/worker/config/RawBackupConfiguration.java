package io.gewu.platform.worker.config;

import io.gewu.platform.contracts.Identity;
import io.gewu.platform.contracts.SourceCatalog.Source;
import io.gewu.platform.worker.ingress.backup.KafkaRawBackup;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gewu.raw-backup.enabled", havingValue = "true")
@EnableConfigurationProperties(RawBackupConfiguration.Settings.class)
public class RawBackupConfiguration {
  @ConfigurationProperties("gewu.raw-backup")
  public record Settings(URI origin, String database, List<Registration> sources) {}

  public record Registration(boolean enabled, String spaceId, String sourceInstanceId,
      String bootstrapServers, String topic, Path credentialsFile) {}

  /** 只接纳部署方显式启用的登记。每个来源有独立的读权限、存储凭据和阻塞线程。 */
  @Bean
  BackupWorkers rawBackupWorkers(Settings settings) throws IOException {
    if (settings.origin() == null || settings.database() == null || settings.sources() == null)
      throw new IllegalArgumentException("RAW_BACKUP_SETTINGS_REQUIRED");

    var tasks = new LinkedHashMap<Source, KafkaRawBackup>();
    for (var entry : settings.sources()) {
      if (!entry.enabled()) continue;
      var source = new Source(new Identity(entry.spaceId()), new Identity(entry.sourceInstanceId()));
      if (tasks.containsKey(source) || entry.bootstrapServers() == null || entry.bootstrapServers().isBlank()
          || entry.topic() == null || entry.credentialsFile() == null || !entry.credentialsFile().isAbsolute())
        throw new IllegalArgumentException("INVALID_RAW_REGISTRATION");

      var credentials = new Properties();
      try (var reader = Files.newBufferedReader(entry.credentialsFile())) {
        credentials.load(reader);
      }

      var broker = new HashMap<String, Object>();
      broker.put("bootstrap.servers", entry.bootstrapServers());
      for (var key : credentials.stringPropertyNames()) {
        if (key.equals("security.protocol") || key.startsWith("sasl.") || key.startsWith("ssl."))
          broker.put(key, credentials.getProperty(key));
        else if (!Set.of("clickhouse.user", "clickhouse.password").contains(key))
          throw new IllegalArgumentException("UNSUPPORTED_RAW_CREDENTIAL");
      }
      tasks.put(source, new KafkaRawBackup(source, entry.topic(), broker, settings.origin(), settings.database(),
          credentials.getProperty("clickhouse.user", ""), credentials.getProperty("clickhouse.password", "")));
    }

    if (tasks.isEmpty()) throw new IllegalArgumentException("ENABLED_RAW_SOURCE_REQUIRED");
    return new BackupWorkers(tasks);
  }

  // 避免备份线程池被 Spring 当成通用执行器。关闭时中断阻塞读取，由消费线程释放各自的客户端。
  public static final class BackupWorkers implements AutoCloseable {
    private final Map<Source, KafkaRawBackup> tasks;

    public Optional<KafkaRawBackup> find(Source source) {
      return Optional.ofNullable(tasks.get(source));
    }

    private final ExecutorService workers;

    BackupWorkers(Map<Source, KafkaRawBackup> tasks) {
      this.tasks = Map.copyOf(tasks);
      workers = Executors.newFixedThreadPool(tasks.size(), runnable -> new Thread(runnable, "raw-backup"));
      tasks.values().forEach(workers::execute);
    }

    @Override public void close() {
      workers.shutdownNow();
    }
  }
}
