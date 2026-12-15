package io.gewu.platform.packages.admission.config;

import com.zaxxer.hikari.*;
import io.gewu.platform.packages.admission.application.AdmissionService;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.*;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.admission.storage.MinioObjectStore;
import io.minio.MinioClient;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Disabled unless explicitly configured. Never creates tables or installs middleware at startup.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gewu.t02.enabled", havingValue = "true")
public class AdmissionConfiguration {
  private final Properties connections;

  public AdmissionConfiguration(Environment environment) throws IOException {
    if (!Arrays.asList(environment.getActiveProfiles()).contains("t02-isolated-test"))
      throw new IllegalStateException("T02_REQUIRES_ISOLATED_TEST_PROFILE");
    connections = load(Path.of(environment.getRequiredProperty("gewu.t02.connections-file")));
  }

  public static Properties load(Path p) throws IOException {
    if (!Files.isRegularFile(p) || Files.size(p) > 65536)
      throw new IOException("INVALID_EXTERNAL_CONFIGURATION");
    var result = new Properties();
    try (var r = Files.newBufferedReader(p)) {
      result.load(r);
    }
    return result;
  }

  public static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank())
      throw new IllegalArgumentException("MISSING_CONFIGURATION_" + key);
    return value;
  }

  @Bean(destroyMethod = "close")
  HikariDataSource admissionDataSource() {
    return dataSource(connections);
  }

  public static HikariDataSource dataSource(Properties p) {
    var c = new HikariConfig();
    c.setJdbcUrl(required(p, "jdbc.url"));
    c.setUsername(required(p, "jdbc.username"));
    c.setPassword(required(p, "jdbc.password"));
    c.setMaximumPoolSize(Integer.parseInt(p.getProperty("jdbc.pool.maximum-size", "4")));
    c.setMinimumIdle(Integer.parseInt(p.getProperty("jdbc.pool.minimum-idle", "0")));
    c.setConnectionTimeout(Long.parseLong(p.getProperty("jdbc.pool.connection-timeout-millis", "10000")));
    c.setInitializationFailTimeout(-1);
    c.setPoolName("package-admission");
    return new HikariDataSource(c);
  }

  public static SqlSessionFactory sessions(javax.sql.DataSource ds) throws Exception {
    var c = new org.apache.ibatis.session.Configuration();
    c.setMapUnderscoreToCamelCase(true);
    c.setArgNameBasedConstructorAutoMapping(true);
    var f = new SqlSessionFactoryBean();
    f.setDataSource(ds);
    f.setConfiguration(c);
    f.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/*Mapper.xml"));
    return f.getObject();
  }

  @Bean
  SqlSessionFactory admissionSqlSessionFactory(HikariDataSource ds) throws Exception {
    return sessions(ds);
  }

  @Bean
  AdmissionStore admissionStore(HikariDataSource ds, SqlSessionFactory f) {
    return new MyBatisAdmissionStore(
        new SqlSessionTemplate(f).getMapper(AdmissionMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(ds)));
  }

  @Bean(destroyMethod = "close")
  MinioClient admissionMinioClient() {
    return minio(connections);
  }

  public static MinioClient minio(Properties p) {
    return MinioClient.builder()
        .endpoint(required(p, "s3.endpoint"))
        .credentials(required(p, "s3.access-key"), required(p, "s3.secret-key"))
        .httpClient(
            new okhttp3.OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(20))
                .writeTimeout(Duration.ofSeconds(20))
                .callTimeout(Duration.ofSeconds(45))
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
            true)
        .build();
  }

  @Bean
  ObjectStore admissionObjects(MinioClient client) {
    return new MinioObjectStore(
        client, required(connections, "s3.bucket"), required(connections, "s3.prefix"));
  }

  @Bean
  TestIdentityRealm admissionIdentities(Environment env) throws IOException {
    return TestIdentityRealm.load(Path.of(env.getRequiredProperty("gewu.t02.identity-file")));
  }

  @Bean
  Clock admissionClock() {
    return Clock.systemUTC();
  }

  @Bean
  AdmissionService admissionService(
      AdmissionStore store, ObjectStore objects, Clock clock, Environment env) throws IOException {
    Path temp = Path.of(env.getRequiredProperty("gewu.t02.temp-directory")).toAbsolutePath();
    Files.createDirectories(temp);
    return new AdmissionService(store, objects, temp, clock);
  }
}
