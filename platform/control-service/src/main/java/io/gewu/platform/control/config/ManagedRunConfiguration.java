package io.gewu.platform.control.config;

import io.gewu.platform.control.application.ManagedRunLifecycle;
import io.gewu.platform.control.persistence.RunTransferMapper;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只有正式宿主提供受信准入、冻结和恢复证明后才开放运行命令。不使用客户端自报的检查点。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBean({ManagedRunLifecycle.AuthoritySource.class, SqlSessionTemplate.class})
public class ManagedRunConfiguration {
  @Bean
  ManagedRunLifecycle managedRunLifecycle(SqlSessionTemplate sql, DataSource source,
                                          ManagedRunLifecycle.AuthoritySource authority) {
    return new ManagedRunLifecycle(sql.getMapper(RunTransferMapper.class),
        new TransactionTemplate(new DataSourceTransactionManager(source)), authority);
  }
}
