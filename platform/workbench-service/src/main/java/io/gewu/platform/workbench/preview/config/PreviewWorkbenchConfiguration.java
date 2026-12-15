package io.gewu.platform.workbench.preview.config;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.contracts.Identity;
import io.gewu.platform.workbench.admission.PackageServiceLocator;
import io.gewu.platform.workbench.preview.api.WorkbenchPreviewOrigins;
import io.gewu.platform.workbench.preview.application.*;
import io.gewu.platform.workbench.preview.client.HttpPackagePreviewClient;
import io.gewu.platform.workbench.preview.domain.PreviewSessionStore;
import io.gewu.platform.workbench.preview.persistence.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.apache.ibatis.session.SqlSessionFactory;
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

/** Explicit test-identity assembly. No startup DDL, private configuration publishing or shared writes. */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.t06.workbench-enabled",havingValue="true")
public class PreviewWorkbenchConfiguration {
  private final Properties connections,proxy;
  private final String actor;
  private final WorkbenchPreviewOrigins origins;
  private final int batch,lifetime,timeout,delay;
  public PreviewWorkbenchConfiguration(Environment env) throws IOException {
    if(!Arrays.asList(env.getActiveProfiles()).contains("t02-isolated-test"))
      throw new IllegalStateException("T06_REQUIRES_ISOLATED_TEST_PROFILE");
    var settings=load(Path.of(env.getRequiredProperty("gewu.t06.workbench-file")));
    connections=load(Path.of(required(settings,"connections.file")));
    proxy=load(Path.of(env.getRequiredProperty("gewu.t02.proxy-file")));
    PackageServiceLocator.applyOverrides(proxy, env);
    actor=new Identity(required(settings,"service.actor")).value();
    origins=new WorkbenchPreviewOrigins(required(settings,"management.origin"),required(settings,"plugin.origin"));
    lifetime=bounded(settings,"preview.lifetime-seconds",600,1,3600);
    timeout=bounded(settings,"request.timeout-millis",5000,50,30000);
    delay=bounded(settings,"reconcile.delay-millis",1000,100,60000);
    batch=bounded(settings,"reconcile.batch",16,1,256);
  }
  private static Properties load(Path path) throws IOException {
    if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("PRIVATE_CONFIGURATION_REQUIRED");
    byte[] bytes; try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) { bytes=input.readNBytes(65537); }
    if(bytes.length>65536) throw new IOException("PRIVATE_CONFIGURATION_LIMIT");
    var result=new Properties();
    try(var reader=new InputStreamReader(new ByteArrayInputStream(bytes),java.nio.charset.StandardCharsets.UTF_8)) { result.load(reader); }
    return result;
  }
  private static String required(Properties p,String key) {
    String value=p.getProperty(key); if(value==null || value.isBlank()) throw new IllegalArgumentException("MISSING_WORKBENCH_CONFIGURATION"); return value;
  }
  private static int bounded(Properties p,String key,int fallback,int min,int max) {
    int value=Integer.parseInt(p.getProperty(key,Integer.toString(fallback)));
    if(value<min || value>max) throw new IllegalArgumentException("WORKBENCH_CONFIGURATION_RANGE"); return value;
  }
  @Bean public WorkbenchPreviewOrigins workbenchPreviewOrigins() { return origins; }
  @Bean(destroyMethod="close") public HikariDataSource previewSessionDataSource() { return PreviewSessionPersistence.dataSource(connections); }
  @Bean public SqlSessionFactory previewSessionSqlSessions(@Qualifier("previewSessionDataSource") HikariDataSource source) throws Exception { return PreviewSessionPersistence.sessions(source); }
  @Bean public PreviewSessionStore previewSessionStore(@Qualifier("previewSessionDataSource") HikariDataSource source,
      @Qualifier("previewSessionSqlSessions") SqlSessionFactory factory) {
    return new MyBatisPreviewSessionStore(new SqlSessionTemplate(factory).getMapper(PreviewSessionMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)));
  }
  @Bean public PackagePreviewClient packagePreviewClient(ObjectProvider<DiscoveryClient> discovery,
      ObjectProvider<LoadBalancerClient> loadBalancer) {
    var locator=new PackageServiceLocator(proxy,discovery==null ? null : discovery.getIfAvailable(), loadBalancer == null ? null : loadBalancer.getIfAvailable());
    return new HttpPackagePreviewClient(locator,actor,required(proxy,"service-bearer"),Duration.ofMillis(timeout));
  }
  @Bean public PreviewSessionService previewSessionService(PreviewSessionStore store,PackagePreviewClient client) {
    return new PreviewSessionService(store,client,Clock.systemUTC(),Duration.ofSeconds(lifetime));
  }
  @Bean public PreviewSessionReconciler previewSessionReconciler(PreviewSessionStore store,PackagePreviewClient client) {
    return new PreviewSessionReconciler(store,client,Clock.systemUTC(),batch);
  }
  @Bean(initMethod="start",destroyMethod="close") public PreviewReconcilePump previewReconcilePump(PreviewSessionReconciler reconciler) {
    return new PreviewReconcilePump(reconciler::tick,Duration.ofMillis(delay));
  }
}
