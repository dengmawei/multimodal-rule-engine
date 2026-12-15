package io.gewu.platform.verification;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class DependencyLinkageTest {
  @Test
  void requiredClientClassesLinkOnJava17WithoutConnectingServers() throws Exception {
    for (String c :
        new String[] {
          "com.alibaba.nacos.api.NacosFactory",
          "org.mybatis.spring.boot.autoconfigure.MybatisAutoConfiguration",
          "com.mysql.cj.jdbc.Driver",
          "io.minio.MinioClient",
          "com.networknt.schema.SchemaRegistry"
        }) assertNotNull(Class.forName(c, false, getClass().getClassLoader()));
    assertEquals(17, Runtime.version().feature());
  }

  @Test
  void schemaLibraryAndJackson3ValidateLocalDeclaredDataWithoutDefaultsOrNetwork() {
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var schema =
        com.networknt.schema.SchemaRegistry.withDefaultDialect(
                com.networknt.schema.SpecificationVersion.DRAFT_2020_12)
            .getSchema(
                mapper.readTree(
                    "{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\",\"minimum\":0}},\"required\":[\"count\"],\"additionalProperties\":false}"));
    assertTrue(schema.validate(mapper.readTree("{\"count\":1}")).isEmpty());
    assertFalse(schema.validate(mapper.readTree("{\"count\":-1}")).isEmpty());
    assertFalse(schema.validate(mapper.readTree("{\"count\":\"1\"}")).isEmpty());
  }
}
