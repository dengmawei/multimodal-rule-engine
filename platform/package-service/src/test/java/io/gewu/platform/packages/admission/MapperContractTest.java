package io.gewu.platform.packages.admission;

import static org.junit.jupiter.api.Assertions.*;

import io.gewu.platform.packages.admission.persistence.AdmissionMapper;
import io.gewu.platform.packages.admission.security.Scope;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class MapperContractTest {
  @Test
  void allMaterialQueriesBindFullScopeWithoutStringSubstitution() throws Exception {
    var c = new Configuration();
    var resources = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
        .getResources("classpath*:mapper/Admission*Mapper.xml");
    for (var resource : resources) {
      try (var in = resource.getInputStream()) {
        new XMLMapperBuilder(in, c, resource.getDescription(), c.getSqlFragments()).parse();
      }
    }
    var params =
        Map.of("s", new Scope("tenant", "org"), "id", "op", "use", "use", "actor", "actor");
    for (String id : List.of("find", "lock", "uses", "release")) {
      String sql =
          c.getMappedStatement(AdmissionMapper.class.getName() + "." + id)
              .getBoundSql(params)
              .getSql();
      assertTrue(sql.contains("tenant_id=?"));
      assertTrue(sql.contains("org_id=?"));
      assertTrue(sql.contains("space_id=?"));
    }
    try (var in = getClass().getResourceAsStream("/mapper/AdmissionMapper.xml")) {
      assertFalse(
          new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).contains("${"));
    }
  }
}
