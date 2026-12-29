package io.gewu.platform.worker.config;

import io.gewu.platform.servicehttp.ServiceEndpoint;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import io.gewu.platform.plan.SamplePlanAdmission;
import io.gewu.platform.plan.WorkerPreparation.IdentityProof;
import io.gewu.platform.plan.WorkerPreparationCodec;
import io.gewu.platform.worker.application.PreparationLedger;
import io.gewu.platform.worker.client.RuntimeControlClient;
import io.gewu.platform.worker.commit.RuntimeAccess;
import io.gewu.platform.worker.host.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.worker-preparation.enabled",havingValue="true")
public class PreparationConfiguration {
  public record Local(Path workspace,String sdkDigest,String controlToken) {}

  private final Properties settings;

  public PreparationConfiguration(Environment environment) throws IOException {
    settings = new Properties();
    if (!Arrays.asList(environment.getActiveProfiles()).contains("t02-isolated-test"))
      throw new IllegalStateException("WORKER_PREPARATION_REQUIRES_ISOLATED_TEST_PROFILE");
    try (var reader = new InputStreamReader(new ByteArrayInputStream(read(environment.getRequiredProperty(
        "gewu.worker-preparation.runtime-file"))),StandardCharsets.UTF_8)) {
      settings.load(reader);
    }
  }

  @Bean Local workerPreparationLocal() throws IOException {
    var workspace = Path.of(required("workspace.directory"));
    if (!Files.isDirectory(workspace,LinkOption.NOFOLLOW_LINKS)) throw new IOException("WORKER_PRIVATE_WORKSPACE_REQUIRED");
    var controlToken = required("control.token");
    if (!controlToken.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("WORKER_CONTROL_TOKEN_REQUIRED");
    return new Local(workspace.toRealPath(),LocalSdkBinding.fingerprint(workspace).value(),controlToken);
  }

  @Bean(destroyMethod="close") PreparationLedger workerLedger(Local local) {
    return new PreparationLedger(new IdentityProof(required("worker.id"),UUID.randomUUID().toString(),local.sdkDigest()),
        Integer.parseInt(settings.getProperty("command.capacity","256")));
  }

  @Bean PackageMaterialClient workerMaterials(Environment env, ObjectProvider<LoadBalancerClient> loadBalancer) {
    String serviceId = env.getProperty("gewu.worker-preparation.package-service-id", "");
    var endpoint = ServiceEndpoint.configured(serviceId.isBlank() ? required("packages.origin") : null,
        serviceId, loadBalancer.getIfAvailable());
    return new PackageMaterialClient(endpoint, required("packages.token"),
        Duration.ofMillis(Long.parseLong(settings.getProperty("request.timeout-millis","15000"))));
  }

  @Bean
  @ConditionalOnProperty(name="gewu.worker-runtime.enabled", havingValue="true")
  RuntimeSamplingSession runtimeSamplingSession(Local local, PreparationLedger ledger, PackageMaterialClient materials,
      Environment env, ObjectProvider<LoadBalancerClient> loadBalancer) {
    String serviceId = env.getProperty("gewu.worker-runtime.control-service-id", "");
    var endpoint = ServiceEndpoint.configured(serviceId.isBlank() ? required("control.origin") : null,
        serviceId, loadBalancer.getIfAvailable());
    var client = new RuntimeControlClient(ledger.identity(), endpoint, local.controlToken(),
        Duration.ofMillis(Long.parseLong(settings.getProperty("request.timeout-millis", "15000"))));
    var limits = new RuntimeSamplingSession.Limits(
        env.getRequiredProperty("gewu.worker-runtime.slots", Integer.class),
        env.getRequiredProperty("gewu.worker-runtime.state-bytes", Long.class),
        env.getRequiredProperty("gewu.worker-runtime.timers", Long.class),
        env.getRequiredProperty("gewu.worker-runtime.recovery-bytes", Long.class));
    var capabilities = env.getRequiredProperty("gewu.worker-preparation.point-capabilities");
    if (capabilities.isBlank()) throw new IllegalArgumentException("GRAPH_CAPABILITY_MISMATCH");
    return new RuntimeSamplingSession(ledger, local.workspace(), materials, limits,
        Set.of(capabilities.split(",")), client, java.time.Clock.systemUTC(),
        env.getProperty("gewu.worker-runtime.resident-threads", Integer.class, 0));
  }

  @Bean
  @ConditionalOnProperty(name="gewu.worker-runtime.enabled", havingValue="true")
  RuntimeAccess.Control runtimeControl(RuntimeSamplingSession session) { return session.control(); }

  @Bean
  @ConditionalOnProperty(name="gewu.worker-runtime.channel-enabled", havingValue="true")
  SamplingPump.Local samplingChannel(Environment env, RuntimeSamplingSession session) throws IOException {
    var kafka = new Properties();
    try (var reader = new InputStreamReader(new ByteArrayInputStream(read(required("channel.kafka-file"))),
        StandardCharsets.UTF_8)) {
      kafka.load(reader);
    }
    var connection = new HashMap<String, Object>();
    kafka.stringPropertyNames().forEach(k -> connection.put(k, kafka.getProperty(k)));
    connection.put("bootstrap.servers", env.getRequiredProperty("gewu.worker-runtime.bootstrap-servers"));
    return new SamplingPump.Local(Map.copyOf(connection), env.getRequiredProperty("gewu.worker-runtime.http-targets"),
        key -> required("point.target." + key + ".token"));
  }

  @Bean PassiveOperatorLoader passiveOperatorLoader(Local local, Environment env,
      PackageMaterialClient client) throws IOException {
    var profile = WorkerPreparationCodec.read(read(required("sample.profile-file")),SamplePlanAdmission.Profile.class);
    DeviceAreaProvider async = null;
    if (env.getProperty("gewu.strict-async.enabled",Boolean.class,false)) {
      String credential = env.getProperty("gewu.strict-async.device-area-token","");
      async = new DeviceAreaProvider(env.getRequiredProperty("gewu.strict-async.device-area-origin"),
          credential.isEmpty() ? null : credential);
    }
    return new PassiveOperatorLoader(local.workspace(), client, profile, local.sdkDigest(),
        env.getProperty("gewu.time-execution.enabled", Boolean.class, false),
        env.getProperty("gewu.time-execution.bounded-stages-enabled", Boolean.class, false), async);
  }

  private String required(String name) {
    var value = settings.getProperty(name);
    if (value==null || value.isBlank()) throw new IllegalArgumentException("WORKER_PREPARATION_CONFIGURATION_REQUIRED");
    return value;
  }

  private static byte[] read(String file) throws IOException {
    if (file.isBlank()) throw new IOException("WORKER_PRIVATE_CONFIGURATION_REQUIRED");
    var path = Path.of(file);
    if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("WORKER_PRIVATE_CONFIGURATION_REQUIRED");
    try (var in = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
      var bytes = in.readNBytes(65537);
      if (bytes.length>65536) throw new IOException("WORKER_CONFIGURATION_LIMIT");
      return bytes;
    }
  }
}
