package io.gewu.platform.control.application;

import io.gewu.platform.asset.AssetCatalog;
import io.gewu.platform.asset.AssetCatalog.Grant;
import io.gewu.platform.contracts.*;
import io.gewu.platform.contracts.AssetBindingSnapshot.ReadScope;
import io.gewu.platform.control.domain.RunStart.Actor;
import io.gewu.platform.control.domain.RunStartException;
import io.gewu.platform.control.ingress.KafkaAcquisitionSource;
import io.gewu.platform.json.DataStreamJsonCodec;
import io.gewu.platform.json.WireException;
import java.util.*;

/** 控制面持有来源与声明，资产目录独占写事务。每次调用重新委托用户身份，不接受自报权限。 */
public final class AcquisitionService {
  @FunctionalInterface
  public interface Authority {
    Actor authorize(String bearer, String spaceId, boolean write);
  }

  public record Preview(int partition, String position, String rawJson, List<DataStreamContract.Reading> readings,
                        String pointer) {}

  private final Identity space;
  private final Authority authority;
  private final KafkaAcquisitionSource kafka;
  private final AssetCatalog catalog;
  private final Set<String> externalTopics;
  private final DataStreamJsonCodec codec = new DataStreamJsonCodec();

  public AcquisitionService(Identity space, Authority authority, KafkaAcquisitionSource kafka, AssetCatalog catalog) {
    this(space, authority, kafka, catalog, Set.of());
  }

  public AcquisitionService(Identity space, Authority authority, KafkaAcquisitionSource kafka,
                            AssetCatalog catalog, Set<String> externalTopics) {
    this.space = space;
    this.authority = authority;
    this.kafka = kafka;
    this.catalog = catalog;
    this.externalTopics = Set.copyOf(externalTopics);
  }

  public Grant access(String bearer, String requested, boolean write) {
    var actor = authority.authorize(bearer, new Identity(requested).value(), write);
    if (!space.value().equals(requested) || !requested.equals(actor.spaceId())) throw new SecurityException();

    var grant = new Grant(new ReadScope(space, Set.of()), write, false, true, actor.validUntilMillis());
    grant.requireAccess(space, write);
    return grant;
  }

  public List<String> topics(Grant grant) {
    grant.requireAccess(space, false);
    return kafka.topics();
  }

  public KafkaAcquisitionSource.Origin inspect(Grant grant, String topic) {
    grant.requireAccess(space, false);
    var origin = kafka.inspect(topic);
    grant.requireAccess(space, false);
    return origin;
  }

  public List<Preview> preview(Grant grant, String topic, DataStreamContract stream,
                               int partition, long position, int limit) {
    requireStream(grant, stream, false);
    var samples = kafka.sample(topic, stream.ref().sourceInstanceId().value(), partition, position, limit);
    catalog.checkPreview(grant, stream);

    var result = new ArrayList<Preview>();
    for (var sample : samples) {
      try {
        var readings = codec.parse(stream, sample.partition(), Long.parseLong(sample.position()), sample.rawJson());
        result.add(new Preview(sample.partition(), sample.position(), sample.rawJson(), readings, null));
      } catch (WireException invalid) {
        // 非法报文仍可定位真实分区和原文，但绝不返回部分字段的读数。
        var pointer = invalid.diagnostic().location().jsonPointer();
        result.add(new Preview(sample.partition(), sample.position(), sample.rawJson(), List.of(),
            pointer == null || pointer.isEmpty() ? "/" : pointer));
      }
    }

    grant.requireAccess(space, false);
    return List.copyOf(result);
  }

  public void register(Grant grant, String topic, DataStreamContract stream,
                       Map<Identity, Map<String, Identity>> batch) {
    requireStream(grant, stream, true);
    // 外部目录只能确认当前完整候选，旧的手工登记入口不能绕过对端撤权或版本核对。
    if (externalTopics.contains(topic)) throw new SecurityException();
    if (batch.isEmpty() || batch.size() > 100) throw new RunStartException("INVALID_BATCH_SIZE", 400);
    var current = kafka.inspect(topic);
    if (!current.sourceInstanceId().equals(stream.ref().sourceInstanceId().value()))
      throw new RunStartException("SOURCE_INSTANCE_CHANGED", 409);

    // 不在数据库锁内发起网络请求。来源实例冻结在正文中，重试不得替换旧声明。
    catalog.registerBatch(grant, stream, batch);
  }

  public AssetCatalog.Directory directory(Grant grant, Identity streamId, Revision revision, Revision parser,
                                          Identity after, int limit) {
    return catalog.directory(grant, space, streamId, revision, parser, after, limit);
  }

  private void requireStream(Grant grant, DataStreamContract stream, boolean write) {
    grant.requireAccess(space, write);
    if (!stream.ref().spaceId().equals(space)) throw new SecurityException();
    if (stream.fields().size() > 32) throw new RunStartException("FIELD_LIMIT", 400);
  }
}
