package io.gewu.platform.control.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.gewu.platform.asset.AssetManagement;
import io.gewu.platform.control.api.AcquisitionController;
import io.gewu.platform.control.api.AssetController;
import io.gewu.platform.control.client.HttpRunPreparationAuthority;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.env.MockEnvironment;

class AcquisitionConfigurationTest {
  @TempDir Path directory;

  private ApplicationContextRunner context() throws IOException {
    var defaults = new ResourcePropertySource("classpath:application.properties");
    var db = Files.writeString(directory.resolve("catalog.properties"),
        "jdbc.url=jdbc:mysql://127.0.0.1:1/catalog\njdbc.username=test\njdbc.password=offline\n");
    return new ApplicationContextRunner()
        .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addLast(defaults))
        .withPropertyValues("gewu.acquisition.database-file=" + db)
        .withBean(HttpRunPreparationAuthority.class, () -> mock(HttpRunPreparationAuthority.class))
        .withUserConfiguration(AcquisitionConfiguration.class, AssetController.class, AcquisitionController.class);
  }

  @Test
  void catalogRoutesKeepMultiplePeersAndLocalSeparate() throws IOException {
    var samples = Path.of("../contract-json/src/test/resources/source-catalog/v1");
    String local = Files.readString(samples.resolve("local/stream.json"));
    String remote = Files.readString(samples.resolve("hybrid/stream.json"));
    String second = remote.replace("kafka.gateway.", "kafka.other.");
    var items = """
        [{"topic":"a","stream":%s,"origin":"","scheduled":false},
         {"topic":"b","stream":%s,"origin":"https://one.example","scheduled":true},
         {"topic":"c","stream":%s,"origin":"https://two.example","scheduled":false}]
        """;
    var env = new MockEnvironment().withProperty("gewu.kafka-source.space-id", "plant-a")
        .withProperty("gewu.acquisition.catalog-credentials-file", "private.properties")
        .withProperty("gewu.acquisition.catalog-sources", items.formatted(local, remote, second));
    var config = new AcquisitionConfiguration();
    var routes = config.catalogSources(env).routes();
    assertThat(routes).hasSize(3);
    assertThat(routes.get("a").peer()).isNull();
    assertThat(routes.get("b").scheduled()).isTrue();
    assertThat(routes.get("c").peer()).isNotNull();
    env.setProperty("gewu.acquisition.catalog-sources", items.formatted(local, remote, remote));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> config.catalogSources(env))
        .hasMessage("INVALID_CATALOG_SOURCE");
  }

  @Test
  void offByDefault() throws IOException {
    context().run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(AssetManagement.class)
        .doesNotHaveBean(AssetController.class).doesNotHaveBean(AcquisitionController.class));
  }

  @Test
  void assetsDoNotRequireBrokerOrExposeSampling() throws IOException {
    context().withPropertyValues("gewu.assets.enabled=true", "gewu.assets.space-id=plant")
        .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(AssetController.class)
            .hasSingleBean(AssetManagement.class).doesNotHaveBean(AcquisitionController.class));
  }

  @Test
  void legacyAcquisitionKeepsBothApisAndOneSpace() throws IOException {
    var broker = Files.writeString(directory.resolve("broker.properties"), "security.protocol=PLAINTEXT\n");
    var legacy = context().withPropertyValues("gewu.acquisition.enabled=true",
        "gewu.kafka-source.space-id=plant", "gewu.kafka-source.topic=temperatures",
        "gewu.kafka-source.bootstrap-servers=127.0.0.1:9092", "gewu.kafka-source.credentials-file=" + broker);
    legacy.run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(AssetController.class)
        .hasSingleBean(AcquisitionController.class));
    legacy.withPropertyValues("gewu.assets.space-id=other")
        .run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseMessage("ASSET_ACQUISITION_SPACE_MISMATCH"));
  }

  @Test
  void standaloneAssetsRequireExplicitSpace() throws IOException {
    context().withPropertyValues("gewu.assets.enabled=true", "gewu.assets.space-id=")
        .run(ctx -> assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class));
  }
}
