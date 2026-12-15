package io.gewu.platform.verification;

import io.gewu.platform.contracts.PackageDigest;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** 从恢复库按原运行的精确包绑定取回对象，原始材料只进入仓库外的演练目录。 */
class RunBackupObjectsIT {
  @Test @Timeout(180)
  void archivesExactlyTheTwoPackagesReferencedByTheRestoredRun() throws Exception {
    var json = JsonMapper.builder().build();
    var proof = json.readTree(Files.readString(Path.of(required("wp17.package-backup-proof"))));
    assertTrue(proof.required("complete").asBoolean());
    assertTrue(proof.hasNonNull("kafkaAcknowledgedOffset"));
    String space = proof.required("space").asText();
    assertTrue(space.matches("space-[0-9a-f]{64}"));
    String run = proof.required("runId").asText();
    Path archive = Path.of(required("wp17.package-backup-private-directory")).toRealPath();
    var digests = archiveRunPackages(space, run, archive).stream().map(Archived::evidence).toList();
    var evidence = SourcePolicy.root().resolve("evidence/wp17/restored-package-archive.json");
    Files.writeString(evidence, json.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("runId", run, "packages", digests)));
  }

  static List<Archived> archiveRunPackages(String space, String run, Path archive) throws Exception {
    assertTrue(space.matches("space-[0-9a-f]{64}"));
    assertTrue(Files.isDirectory(archive));
    assertFalse(archive.startsWith(SourcePolicy.root().toRealPath().getParent()));
    var settings = readConnections(Path.of(required("t02.connections")));
    assertTrue(settings.getProperty("jdbc.url").startsWith("jdbc:mysql://127.0.0.1:"));
    assertEquals("gewu-it-packages", settings.getProperty("s3.bucket"));
    String prefix = settings.getProperty("s3.prefix");
    assertTrue(prefix.matches("[A-Za-z0-9_-]+/"));

    var archived = new ArrayList<Archived>();
    try (var db = PreviewApplicationsIT.evidenceConnection();
        var objects = objectStore(settings)) {
      db.setReadOnly(true);
      var bindings = references(db, space, run);
      assertEquals(2, bindings.size());
      for (var binding : bindings) {
        var material = material(db, space, binding);
        assertTrue(material.objectKey().matches(space + "/[0-9a-f-]{36}/[0-9a-f-]{36}\\.zip"));
        assertTrue(material.size() >= 0 && material.size() <= (64L << 20));
        var request = GetObjectArgs.builder().bucket("gewu-it-packages").object(prefix + material.objectKey());
        if (material.versionId() != null) request.versionId(material.versionId());
        if (material.etag() != null) request.matchETag(material.etag());
        var digest = new PackageDigest(binding.digest());
        var destination = archive.resolve(digest.value().substring("sha256:".length()) + ".zip");
        try (var bytes = objects.getObject(request.build());
            var output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW)) {
          // 备份复制仍执行包材料的既有上界，避免归档中断留下无法判定的内容。
          long remaining = material.size();
          byte[] block = new byte[8192];
          while (remaining != 0) {
            int length = bytes.read(block, 0, (int) Math.min(block.length, remaining));
            assertTrue(length > 0, "对象实际长度小于原接纳记录");
            output.write(block, 0, length);
            remaining -= length;
          }
          assertEquals(-1, bytes.read(), "对象实际长度超过原接纳记录");
        }
        assertEquals(digest.value(), "sha256:" + CatalogLifecycleNginxIT.hashFile(destination));
        archived.add(new Archived(digest, material, destination));
      }
    }
    return List.copyOf(archived);
  }

  static List<Map<String, Object>> restoreRunPackages(List<Archived> archived, Path restoreConnections) throws Exception {
    var settings = readConnections(restoreConnections);
    assertTrue(settings.getProperty("s3.endpoint").matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}"));
    String bucket = settings.getProperty("s3.bucket");
    assertEquals("gewu-it-packages", bucket);
    String prefix = settings.getProperty("s3.prefix");
    assertTrue(prefix.matches("wp17-restore-[a-f0-9]{32}/"));

    var evidence = new ArrayList<Map<String, Object>>();
    try (var target = objectStore(settings)) {
      // 目标是本轮私有回环服务。创建空桶并恢复原对象键，原环境凭据不会进入恢复配置。
      target.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
      for (var entry : archived) {
        var material = entry.material();
        assertNull(material.versionId(), "本轮恢复夹具验证无版本对象");
        assertNotNull(material.etag(), "需要原接纳记录中的 ETag");
        String key = prefix + material.objectKey();
        try (var bytes = Files.newInputStream(entry.file())) {
          var restored = target.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(bytes, material.size(), -1L)
              .contentType("application/zip").build());
          assertEquals(material.etag(), restored.etag(), "恢复对象必须满足原持久材料的 ETag 条件");
          assertNull(restored.versionId());
        }
        var digest = MessageDigest.getInstance("SHA-256");
        try (var read = target.getObject(GetObjectArgs.builder().bucket(bucket).object(key).matchETag(material.etag()).build())) {
          assertEquals(material.size(), Long.parseLong(read.headers().get("Content-Length")));
          byte[] buffer = new byte[8192];
          for (int length; (length = read.read(buffer)) != -1;) digest.update(buffer, 0, length);
        }
        assertEquals(entry.digest().value(), "sha256:" + HexFormat.of().formatHex(digest.digest()));
        evidence.add(Map.of("digest", entry.digest().value(), "bytes", material.size(), "etagMatched", true));
      }
    }
    return List.copyOf(evidence);
  }

  private static Properties readConnections(Path file) throws Exception {
    var settings = new Properties();
    try (var reader = Files.newBufferedReader(file)) { settings.load(reader); }
    return settings;
  }

  private static MinioClient objectStore(Properties settings) {
    return MinioClient.builder().endpoint(settings.getProperty("s3.endpoint"))
        .credentials(settings.getProperty("s3.access-key"), settings.getProperty("s3.secret-key")).build();
  }

  private static List<Binding> references(Connection db, String space, String run) throws Exception {
    var bindings = new ArrayList<Binding>();
    try (var query = db.prepareStatement("SELECT source_operation_id,digest FROM package_run_reference "
        + "WHERE space_id=? AND run_id=? ORDER BY digest")) {
      query.setString(1, space);
      query.setString(2, run);
      try (var rows = query.executeQuery()) {
        while (rows.next()) bindings.add(new Binding(rows.getString(1), rows.getString(2)));
      }
    }
    return bindings;
  }

  private static Material material(Connection db, String space, Binding binding) throws Exception {
    try (var query = db.prepareStatement("SELECT object_key,byte_size,version_id,etag FROM package_upload "
        + "WHERE operation_id=? AND space_id=? AND digest=?")) {
      query.setString(1, binding.operation());
      query.setString(2, space);
      query.setString(3, binding.digest());
      try (var rows = query.executeQuery()) {
        assertTrue(rows.next(), "恢复后的精确包引文必须能找到接纳对象");
        var material = new Material(rows.getString(1), rows.getLong(2), rows.getString(3), rows.getString(4));
        assertFalse(rows.next());
        return material;
      }
    }
  }

  private static String required(String key) {
    return java.util.Objects.requireNonNull(System.getProperty(key), key);
  }

  private record Binding(String operation, String digest) {}
  private record Material(String objectKey, long size, String versionId, String etag) {}
  record Archived(PackageDigest digest, Material material, Path file) {
    Map<String, Object> evidence() {
      return Map.of("digest", digest.value(), "bytes", material.size(),
          "versionBound", material.versionId() != null, "verified", true);
    }
  }
}
