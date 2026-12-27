package io.gewu.platform.workbench.preview.config;

import io.gewu.platform.workbench.graph.application.GraphRunPreparation;
import io.gewu.platform.workbench.graph.application.GraphWorkbenchService;
import io.gewu.platform.workbench.graph.client.HttpPackageGraphClient;
import io.gewu.platform.workbench.graph.domain.GraphDraftStore;
import io.gewu.platform.workbench.graph.persistence.GraphDraftMapper;
import io.gewu.platform.workbench.preview.persistence.*;
import io.gewu.platform.workbench.preview.trial.*;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="gewu.isolated-trial.enabled", havingValue="true")
public class IsolatedTrialConfiguration {
  @Bean
  IsolatedTrials isolatedTrials(HttpPackageGraphClient permissions, GraphDraftStore drafts,
      GraphRunPreparation preparation, SqlSessionTemplate graphSaveSessions,
      @Qualifier("graphSaveDataSource") DataSource dataSource, Environment env,
      Optional<IsolatedTrials.TargetChecks> checks, Optional<GraphWorkbenchService> workbench) {
    var catalog = new TrialCatalog(Path.of(env.getRequiredProperty("gewu.isolated-trial.directory")),
        preparation, drafts, workbench);
    var clock = Clock.systemUTC();
    var store = new MyBatisTrialStore(graphSaveSessions.getMapper(GraphDraftMapper.class),
        graphSaveSessions.getMapper(GraphIsolatedTrialMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)), clock);

    return new IsolatedTrials(permissions, catalog, store, clock, checks);
  }
}
