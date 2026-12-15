package io.gewu.platform.packages.admission;

import com.zaxxer.hikari.HikariDataSource;
import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.persistence.*;
import io.gewu.platform.packages.admission.storage.MinioObjectStore;
import io.minio.MinioClient;
import java.nio.file.*;
import java.util.Properties;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Only opt-in real integration. No embedded DB and no silently skipped connection failures. */
final class ExternalEnvironment implements AutoCloseable {
  final HikariDataSource ds;
  final MinioClient client;
  final AdmissionMapper mapper;
  final TransactionTemplate tx;
  final MyBatisAdmissionStore store;
  final MinioObjectStore objects;

  ExternalEnvironment(Path config) throws Exception {
    Properties p = AdmissionConfiguration.load(config);
    if (!p.getProperty("jdbc.url", "")
        .matches("jdbc:mysql://" + approvedMysqlHostPattern() + ":3306/gewu_it\\?.*"))
      throw new IllegalStateException("AUTHORIZED_TEST_DATABASE_REQUIRED");
    if (!"gewu-it-packages".equals(p.getProperty("s3.bucket"))
        || !"wp01-t02/".equals(p.getProperty("s3.prefix")))
      throw new IllegalStateException("AUTHORIZED_TEST_PREFIX_REQUIRED");
    ds = AdmissionConfiguration.dataSource(p);
    client = AdmissionConfiguration.minio(p);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    mapper =
        new SqlSessionTemplate(AdmissionConfiguration.sessions(ds))
            .getMapper(AdmissionMapper.class);
    store = new MyBatisAdmissionStore(mapper, tx);
    objects = new MinioObjectStore(client, p.getProperty("s3.bucket"), p.getProperty("s3.prefix"));
  }

  public void close() throws Exception {
    try {
      client.close();
    } finally {
      ds.close();
    }
  }

  // 允许的数据库主机由测试环境独立指定。缺失或格式不合法时，在打开连接前拒绝。
  private static String approvedMysqlHostPattern() {
    String host = System.getenv("GEWU_IT_MYSQL_HOST");
    if (host == null || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) {
      throw new IllegalStateException("GEWU_IT_MYSQL_HOST required for external tests");
    }
    return java.util.regex.Pattern.quote(host);
  }
}
