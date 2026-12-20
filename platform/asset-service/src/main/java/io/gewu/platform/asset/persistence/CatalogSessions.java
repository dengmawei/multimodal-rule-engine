package io.gewu.platform.asset.persistence;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.Function;
import javax.sql.DataSource;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

/** 资产库拥有独立事务，数据源的创建和关闭由装配方负责。 */
public final class CatalogSessions {
  private final SqlSessionFactory factory;

  public CatalogSessions(DataSource source) {
    var config = new Configuration(new Environment("asset", new JdbcTransactionFactory(), source));
    for (String name : List.of("StreamRevision", "AcquisitionDevice", "AcquisitionPoint",
        "BindingSnapshot", "SnapshotReference", "AssetDirectory")) {
      String resource = "mapper/" + name + "Mapper.xml";
      try (var input = Resources.getResourceAsStream(resource)) {
        new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
      } catch (IOException ex) {
        throw new UncheckedIOException(ex);
      }
    }
    factory = new SqlSessionFactoryBuilder().build(config);
  }

  public <T> T transaction(Function<CatalogMapper, T> action) {
    // 目录只追加。等待唯一键竞争结束后读取已提交胜者，核对是否为相同内容的重试。
    try (var session = factory.openSession(TransactionIsolationLevel.READ_COMMITTED)) {
      T result = action.apply(session.getMapper(CatalogMapper.class));
      session.commit();
      return result;
    }
  }
}
