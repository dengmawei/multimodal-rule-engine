package io.gewu.platform.control.config;

import io.gewu.platform.control.application.ManagedRunLifecycle;
import io.gewu.platform.control.application.PartitionAuthority;
import io.gewu.platform.control.application.ManagedRunCommands;
import io.gewu.platform.control.application.ManagedRunHost;
import io.gewu.platform.control.application.RunPreparationAuthority;
import io.gewu.platform.control.client.ControlJson;
import java.time.Clock;
import java.nio.charset.StandardCharsets;
import io.gewu.platform.control.persistence.RunTransferMapper;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只有正式宿主提供受信准入、冻结和恢复证明后才开放运行命令。不使用客户端自报的检查点。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name="gewu.managed-runs.enabled", havingValue="true")
public class ManagedRunConfiguration {
  @Bean
  ManagedRunHost managedRunHost(Environment env) {
    return new ManagedRunHost(() -> ControlJson.read(env.getProperty("gewu.managed-runs.grants", "[]")
        .getBytes(StandardCharsets.UTF_8), ManagedRunHost.Policy[].class), Clock.systemUTC());
  }

  @Bean
  ManagedRunCommands managedRunCommands(RunPreparationAuthority auth, ManagedRunHost host,
                                        ManagedRunLifecycle runs, SqlSessionTemplate sql) {
    return new ManagedRunCommands(auth, host, runs, sql.getMapper(RunTransferMapper.class), Clock.systemUTC());
  }

  @Bean
  PartitionAuthority partitionAuthority(ManagedRunLifecycle runs, SqlSessionTemplate sql) {
    return new PartitionAuthority(runs, sql.getMapper(RunTransferMapper.class), java.time.Clock.systemUTC());
  }

  @Bean
  ManagedRunLifecycle managedRunLifecycle(SqlSessionTemplate sql, DataSource source,
                                          ManagedRunLifecycle.AuthoritySource authority) {
    return new ManagedRunLifecycle(sql.getMapper(RunTransferMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), authority);
  }
}
