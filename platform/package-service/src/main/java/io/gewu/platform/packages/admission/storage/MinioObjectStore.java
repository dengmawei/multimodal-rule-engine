package io.gewu.platform.packages.admission.storage;

import io.gewu.platform.packages.admission.domain.ObjectStore;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import java.io.*;
import java.nio.file.*;
import java.util.Map;

/**
 * Explicit bucket/prefix, immutable attempt keys; ETag is only an access condition, never SHA-256.
 */
public final class MinioObjectStore implements ObjectStore {
  private final MinioClient client;
  private final String bucket, prefix;

  public MinioObjectStore(MinioClient client, String bucket, String prefix) {
    this.client = client;
    if (bucket == null || !bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]"))
      throw new IllegalArgumentException("bucket required");
    if (prefix == null || !prefix.matches("[a-zA-Z0-9_-]+/"))
      throw new IllegalArgumentException("one explicit safe prefix required");
    this.bucket = bucket;
    this.prefix = prefix;
  }

  private String name(String key) {
    if (key == null || !key.matches("space-[0-9a-f]{64}/[0-9a-f-]{36}/[0-9a-f-]{36}\\.zip"))
      throw new IllegalArgumentException("host attempt key required");
    return prefix + key;
  }

  public Receipt put(String key, Path bytes, long size, String digest) throws IOException {
    String object = name(key);
    // This is defensive existence checking, not an atomic S3 create guarantee. A durable
    // AdmissionStore.claim exclusively authorizes this attempt/key, including across processes.
    // Unknown outcomes are reconciled, never put again. Some legacy servers ignore If-None-Match.
    try {
      client.statObject(StatObjectArgs.builder().bucket(bucket).object(object).build());
      throw new IOException("OBJECT_ALREADY_EXISTS");
    } catch (ErrorResponseException e) {
      if (!"NoSuchKey".equals(e.errorResponse().code())) throw safe(e);
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw safe(e);
    }
    try (var in = Files.newInputStream(bytes)) {
      // T02 is bounded to 64 MiB. Single PUT avoids an unfinished multipart responsibility.
      if (size < 0 || size > (64L << 20)) throw new IOException("OBJECT_SIZE_LIMIT");
      var r =
          client.putObject(
              PutObjectArgs.builder().bucket(bucket).object(object).stream(in, size, 64L << 20)
                  .extraHeaders(Map.of("If-None-Match", "*"))
                  .userMetadata(Map.of("sha256", digest.substring(7)))
                  .contentType("application/octet-stream")
                  .build());
      return new Receipt(r.versionId(), r.etag());
    } catch (Exception e) {
      throw safe(e);
    }
  }

  public Stored open(String key, String version) throws IOException {
    String object = name(key);
    try {
      requireExactVersionPolicy(version);
      var stat =
          client.statObject(
              StatObjectArgs.builder().bucket(bucket).object(object).versionId(version).build());
      var stream =
          client.getObject(
              GetObjectArgs.builder()
                  .bucket(bucket)
                  .object(object)
                  .versionId(stat.versionId())
                  .matchETag(stat.etag())
                  .build());
      return new Stored(stream, stat.size(), stat.versionId(), stat.etag());
    } catch (Exception e) {
      throw safe(e);
    }
  }

  public void delete(String key, String version) throws IOException {
    String object = name(key);
    try {
      requireExactVersionPolicy(version);
      client.removeObject(
          RemoveObjectArgs.builder().bucket(bucket).object(object).versionId(version).build());
    } catch (Exception e) {
      throw safe(e);
    }
  }

  /**
   * 没有版本号的历史材料只允许在未启用版本的桶中访问/删除。
   * 启用或暂停版本后，“最新对象不存在”可能只是删除标记；不能据此确认原责任终结。
   * 读不到桶策略同样保留责任，不降级为无版本删除。已持久记录的显式版本不依赖最新指针。
   */
  private void requireExactVersionPolicy(String version) throws Exception {
    if(version!=null)return;
    var policy=client.getBucketVersioning(GetBucketVersioningArgs.builder().bucket(bucket).build());
    if(policy==null||policy.status()!=io.minio.messages.VersioningConfiguration.Status.OFF)
      throw new IOException("OBJECT_VERSION_NOT_BOUND");
  }

  private IOException safe(Exception e) {
    if (e instanceof ErrorResponseException r
        && ("NoSuchKey".equals(r.errorResponse().code())
            || "NoSuchVersion".equals(r.errorResponse().code()))) return new Missing();
    return new IOException("OBJECT_ACCESS_FAILED");
  }
}
