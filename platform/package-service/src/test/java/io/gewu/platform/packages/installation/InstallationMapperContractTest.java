package io.gewu.platform.packages.installation;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.packages.admission.security.Scope;
import io.gewu.platform.packages.installation.persistence.InstallationMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class InstallationMapperContractTest {
  @Test
  void scopedReadsAndTransitionsNeverUseStringSubstitutionOrDropFences() throws Exception {
    var c = new Configuration();
    var resources = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
        .getResources("classpath*:mapper/Installation*Mapper.xml");
    for (var resource : resources) {
      try (var in = resource.getInputStream()) {
        new XMLMapperBuilder(in, c, resource.getDescription(), c.getSqlFragments()).parse();
      }
    }
    for (String id :
        List.of(
            "find",
            "lock",
            "catalog",
            "lockCatalog",
            "findAlias",
            "claim",
            "publish",
            "reject",
            "packageBinding",
            "index",
            "attemptIndex",
            "publishedAttemptExists",
            "resources",
            "attempt",
            "revalidation",
            "lockRevalidation",
            "cancellation",
            "lockCancellation",
            "currentCancellation",
            "entryPhase",
            "workspaceFingerprint",
            "reopen",
            "finishAttempt",
            "cleanAttempt")) {
      var parameters = new HashMap<String, Object>();
      parameters.put("s", new Scope("tenant", "org"));
      String sql =
          c.getMappedStatement(InstallationMapper.class.getName() + "." + id)
              .getBoundSql(parameters)
              .getSql();
      assertTrue(sql.contains("tenant_id=?"), id);
      assertTrue(sql.contains("org_id=?"), id);
      assertTrue(sql.contains("space_id=?"), id);
      if (List.of("claim", "publish", "reject", "reopen").contains(id))
        assertTrue(sql.contains("revision=?"), id);
      if (List.of("publish", "reject").contains(id)) {
        assertTrue(sql.contains("owner_host_id=?"), id);
        assertTrue(sql.contains("attempt_id=?"), id);
        assertTrue(sql.contains("state='VALIDATING'"), id);
      }
      if (id.equals("reopen")) {
        assertTrue(sql.contains("catalog_generation=?"));
        // 已禁用成功包亦可重验，但不能从 AVAILABLE/REMOVED 绕过禁用与墓碑。
        assertTrue(sql.contains("state IN ('REJECTED','DISABLED')"));
        assertTrue(sql.contains("attempt_id=?"));
        assertTrue(sql.contains("manifest_json=CASE WHEN catalog_use_id IS NULL THEN NULL ELSE manifest_json END"));
      }
    }
    try (var in = getClass().getResourceAsStream("/mapper/InstallationMapper.xml")) {
      assertFalse(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains("${"));
    }
  }
}
