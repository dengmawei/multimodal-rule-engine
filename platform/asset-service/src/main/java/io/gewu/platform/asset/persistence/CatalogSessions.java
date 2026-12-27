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
    config.setLocalCacheScope(LocalCacheScope.STATEMENT);
    for (String name : List.of("StreamRevision", "AcquisitionDevice", "AcquisitionPoint",
        "BindingSnapshot", "SnapshotReference", "AssetDirectory", "SourcePreview", "SourcePoint",
        "DirectoryTemplate", "DirectoryInstance", "DirectoryGroup", "DirectorySpec",
        "DirectoryPoint", "DirectoryBinding", "DirectoryMember", "DirectoryVersion",
        "TemplateRelease", "AttributeDefinition", "AttributeConfirmation", "AssetRelation",
        "PointProduction", "PointActivity", "ResourceVersion", "CalendarSegment",
        "CalendarDefault", "ResourceHold")) {
      String resource = "mapper/" + name + "Mapper.xml";
      try (var input = Resources.getResourceAsStream(resource)) {
        new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
      } catch (IOException ex) {
        throw new UncheckedIOException(ex);
      }
    }
    factory = new SqlSessionFactoryBuilder().build(config);
  }

  /** 单表分批读取必须共享同一个 InnoDB 一致性视图。 */
  public <T> T read(Function<CatalogMapper, T> action) {
    try (var session = factory.openSession(TransactionIsolationLevel.REPEATABLE_READ)) {
      return action.apply(session.getMapper(CatalogMapper.class));
    }
  }

  public <T> T transaction(Function<CatalogMapper, T> action) {
    // 采集登记和冻结等待唯一键竞争后复核正文。编辑目录先锁空间，再以当前修订决策。
    try (var session = factory.openSession(TransactionIsolationLevel.READ_COMMITTED)) {
      T result = action.apply(session.getMapper(CatalogMapper.class));
      session.commit();
      return result;
    }
  }
}
