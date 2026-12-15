package io.gewu.platform.packages.admission;

import io.gewu.platform.packages.admission.config.AdmissionConfiguration;
import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import io.gewu.platform.packages.preview.domain.PreviewRead;
import io.gewu.platform.packages.preview.persistence.*;
import java.nio.file.*;
import org.mybatis.spring.SqlSessionTemplate;

/** Test-only process actually owns a durable read and opens the protected S3 source. */
public final class PreviewReadProcess {
  public static void main(String[] args) throws Exception {
    try (var env = new ExternalEnvironment(Path.of(args[0]))) {
      var scope = new Scope(args[1], args[2]);
      var session = new SqlSessionTemplate(AdmissionConfiguration.sessions(env.ds));
      var store = new MyBatisPreviewGrantStore(session.getMapper(PreviewGrantMapper.class),
          session.getMapper(InstallationMapper.class), env.mapper, env.tx, java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC));
      var process = ProcessHandle.current();
      var owner = new PreviewRead.Owner(args[6], process.pid(), process.info().startInstant().orElseThrow().toString());
      store.beginRead(scope, args[3], args[4], args[5], owner, 2000);
      var grant = store.get(scope, args[3]);
      var source = env.store.get(scope, grant.sourceOperationId());
      try (var input = env.objects.open(source.objectKey(), source.versionId())) {
        if (input.stream().read() < 0) throw new IllegalStateException("actual package source required");
        Files.writeString(Path.of(args[7]), "ACTUAL_SOURCE_OPEN", StandardOpenOption.CREATE_NEW);
        Thread.sleep(60_000);
      }
      store.endRead(scope, args[3], args[4], owner);
    }
  }
}
