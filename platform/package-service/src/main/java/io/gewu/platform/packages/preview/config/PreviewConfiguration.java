package io.gewu.platform.packages.preview.config;

import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.domain.*;
import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.TestIdentityRealm;
import io.gewu.platform.packages.installation.domain.InstallationStore;
import io.gewu.platform.packages.installation.host.HostWorkspace;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.preview.api.PreviewOrigins;
import io.gewu.platform.packages.preview.application.*;
import io.gewu.platform.packages.preview.domain.*;
import io.gewu.platform.packages.preview.persistence.*;
import io.gewu.platform.packages.validation.ValidationProfile;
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

/** Explicit opt-in. Private key and paths are local configuration, never carried through Nacos. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.t06.enabled", havingValue="true")
public class PreviewConfiguration {
  private final Properties settings;
  private final byte[] key;
  private final Path temp;
  private final PreviewOrigins origins;
  public PreviewConfiguration(Environment env) throws IOException {
    if (!Arrays.asList(env.getActiveProfiles()).contains("t02-isolated-test")
        || !env.getProperty("gewu.t02.enabled", Boolean.class, false)
        || !env.getProperty("gewu.t05.enabled", Boolean.class, false))
      throw new IllegalStateException("T06_REQUIRES_ISOLATED_CATALOG_BOUNDARY");
    settings = AdmissionConfiguration.load(Path.of(env.getRequiredProperty("gewu.t06.runtime-file")));
    Path keyPath = Path.of(required("resource.key-file")).toAbsolutePath().normalize();
    if (!Files.isRegularFile(keyPath, LinkOption.NOFOLLOW_LINKS)) throw new IOException("PREVIEW_PRIVATE_KEY_REQUIRED");
    try (var input = Files.newInputStream(keyPath, LinkOption.NOFOLLOW_LINKS)) { key = input.readNBytes(33); }
    if (key.length != 32) throw new IOException("PREVIEW_PRIVATE_KEY_LENGTH");
    temp = Path.of(required("resource.temp-directory")).toAbsolutePath().normalize();
    if (!Files.isDirectory(temp, LinkOption.NOFOLLOW_LINKS)) throw new IOException("PREVIEW_PRIVATE_TEMP_REQUIRED");
    origins = new PreviewOrigins(required("management.origin"), required("plugin.origin"));
  }
  private String required(String name) { return AdmissionConfiguration.required(settings, name); }
  private int number(String name, int fallback) { return Integer.parseInt(settings.getProperty(name, Integer.toString(fallback))); }
  @Bean public PreviewOrigins previewOrigins() { return origins; }
  @Bean public PreviewCredentials previewCredentials() { return new PreviewCredentials(key); }
  @Bean public PreviewRead.Owner previewReadOwner(HostWorkspace host) {
    var process = ProcessHandle.current();
    return new PreviewRead.Owner(host.fingerprint().value(), process.pid(), process.info().startInstant().orElseThrow().toString());
  }
  @Bean public PreviewGrantStore previewGrantStore(DataSource ds, SqlSessionFactory factory) {
    var session = new SqlSessionTemplate(factory);
    return new MyBatisPreviewGrantStore(session.getMapper(PreviewGrantMapper.class), session.getMapper(InstallationMapper.class),
        session.getMapper(AdmissionMapper.class), new TransactionTemplate(new DataSourceTransactionManager(ds)));
  }
  @Bean public PreviewResourceReader previewResourceReader(PreviewGrantStore grants, AdmissionStore materials,
      InstallationStore catalog, ObjectStore objects, PreviewRead.Owner owner) {
    return new PreviewResourceReader(grants, materials, catalog, objects, temp, ValidationProfile.defaults(), owner,
        number("resource.max-bytes", 8 * 1024 * 1024), number("resource.concurrent-reads", 4));
  }
  @Bean public PreviewGrantService previewGrantService(PreviewGrantStore store, PreviewCredentials credentials, Clock clock) {
    return new PreviewGrantService(store, credentials, clock, Duration.ofSeconds(number("preview.lifetime-seconds", 600)));
  }
  @Bean public PreviewAccessService previewAccessService(PreviewGrantStore store, PreviewResourceReader reader,
      TestIdentityRealm realm, Clock clock) {
    return new PreviewAccessService(store, reader, realm, clock);
  }
  @Bean public PreviewConfigurationService previewConfigurationService(PreviewGrantService grants,PreviewResourceReader reader,Clock clock) {
    return new PreviewConfigurationService(grants,reader,clock);
  }
}
