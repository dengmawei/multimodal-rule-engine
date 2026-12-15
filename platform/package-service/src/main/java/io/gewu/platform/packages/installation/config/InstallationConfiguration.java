package io.gewu.platform.packages.installation.config;

import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.installation.application.*;
import io.gewu.platform.packages.installation.domain.InstallationStore;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.*;
import io.gewu.platform.packages.loading.TrustedPluginPolicy;
import io.gewu.platform.packages.validation.ValidationProfile;
import io.gewu.platform.verifier.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Explicit isolated-test assembly. No default credentials, migrations, runtime paths or trust. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "gewu.t05.enabled", havingValue = "true")
public class InstallationConfiguration {
  private final Properties settings;
  private final byte[] policy;
  private final TrustedPluginPolicy trusted;

  public InstallationConfiguration(Environment env) throws IOException {
    if (!Arrays.asList(env.getActiveProfiles()).contains("t02-isolated-test")
        || !env.getProperty("gewu.t02.enabled", Boolean.class, false))
      throw new IllegalStateException("T05_REQUIRES_ISOLATED_ADMISSION_BOUNDARY");
    settings =
        AdmissionConfiguration.load(Path.of(env.getRequiredProperty("gewu.t05.runtime-file")));
    try (var in = Files.newInputStream(path("trust.file"))) {
      policy = in.readNBytes(65537);
    }
    trusted = TrustedPluginPolicy.read(new ByteArrayInputStream(policy));
  }

  private String required(String name) {
    return AdmissionConfiguration.required(settings, name);
  }

  private Path path(String name) {
    return Path.of(required(name)).toAbsolutePath().normalize();
  }

  private int number(String name, int fallback) {
    return Integer.parseInt(settings.getProperty(name, Integer.toString(fallback)));
  }

  @Bean
  InstallationStore installationStore(DataSource ds, SqlSessionFactory sessions) {
    var template = new SqlSessionTemplate(sessions);
    return new MyBatisInstallationStore(
        template.getMapper(InstallationMapper.class),
        template.getMapper(AdmissionMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(ds)));
  }

  @Bean
  HostWorkspace installationWorkspace() throws IOException {
    return new HostWorkspace(
        path("workspace.directory"), required("host.id"), required("workspace.id"));
  }

  @Bean
  ProcessSupervisor installationSupervisor() throws IOException {
    return new ProcessSupervisor(
        new RuntimeLayout(
            path("runtime.java"),
            path("runtime.verifier"),
            path("runtime.contracts"),
            path("runtime.sdk")));
  }

  @Bean(destroyMethod = "close")
  InstallationCoordinator installationCoordinator(
      InstallationStore store,
      AdmissionStore materials,
      ObjectStore objects,
      HostWorkspace host,
      ProcessSupervisor supervisor)
      throws IOException {
    return new InstallationCoordinator(
        store,
        materials,
        objects,
        host,
        ValidationProfile.defaults(),
        policy,
        supervisor,
        required("service.actor"),
        Duration.ofSeconds(number("entry.timeout-seconds", 30)),
        number("entry.capacity", 4));
  }

  @Bean
  InstallationDriver installationDriver(
      InstallationStore store, InstallationCoordinator coordinator, HostWorkspace host) {
    return new InstallationDriver(store, coordinator, host, number("scan.batch-size", 32));
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  InstallationPump installationPump(InstallationDriver driver) {
    return new InstallationPump(driver, number("scan.delay-millis", 250));
  }

  @Bean
  TrustedPluginPolicy installedPackageTrustPolicy() {
    return trusted;
  }

  @Bean
  InstallationService installationService(
      InstallationStore store, InstallationCoordinator coordinator, Clock clock) {
    return new InstallationService(store, coordinator.binding(), trusted::permits, clock);
  }
}
