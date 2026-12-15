package io.gewu.platform.packages.preview;

import static org.junit.jupiter.api.Assertions.*;
import io.gewu.platform.contracts.*;
import io.gewu.platform.packages.preview.application.SchemaConfigurationValidator;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.archive.ArchiveIndex;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SchemaConfigurationValidatorTest {
  @TempDir Path temp;
  static final String DIALECT="\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",";
  ArchiveIndex files(Map<String,String> docs) throws Exception {
    var entries=new LinkedHashMap<String,ArchiveIndex.Entry>();
    for(var e:docs.entrySet()) {var file=temp.resolve(e.getKey());Files.createDirectories(file.getParent());
      byte[] bytes=e.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);Files.write(file,bytes);
      entries.put(e.getKey(),new ArchiveIndex.Entry(e.getKey(),false,file,bytes.length,PackageDigest.ofBytes(bytes)));}
    return new ArchiveIndex(entries);
  }
  ValidationContext context(){return new ValidationContext(new Identity("schema-preview"),temp,()->false);}
  SchemaConfigurationValidator validator(){return new SchemaConfigurationValidator(ValidationProfile.defaults(),100000);}
  @Test void exactStringsMissingNullDefaultsAndErrorPointers() throws Exception {
    var index=files(Map.of("schemas/config.json","{"+DIALECT+"\"type\":\"object\",\"required\":[\"factor\"],\"additionalProperties\":false,\"properties\":{\"factor\":{\"type\":\"string\",\"minLength\":1},\"large\":{\"type\":\"string\"},\"optional\":{\"type\":\"string\",\"default\":\"unchanged\"},\"nullable\":{\"type\":[\"string\",\"null\"]}}}"));
    String config="{\"factor\":\"0.000000000000000001\",\"large\":\"9223372036854775807\",\"nullable\":null}";
    var valid=validator().validate(index,"schemas/config.json",config,context());
    assertEquals("VALID",valid.status());assertTrue(valid.issues().isEmpty());
    var invalid=validator().validate(index,"schemas/config.json","{\"factor\":null}",context());
    assertEquals("INVALID",invalid.status());assertEquals("/factor",invalid.issues().get(0).instancePointer());
    assertEquals("type",invalid.issues().get(0).keyword());
    assertEquals("INVALID",validator().validate(index,"schemas/config.json","{}",context()).status());
  }
  @Test void packageRefsAndFixedHostSchemaAreLocalAndFormatRemainsAnnotation() throws Exception {
    var index=files(Map.of("schemas/config.json","{"+DIALECT+"\"type\":\"object\",\"properties\":{\"name\":{\"$ref\":\"names.json#/$defs/name\"},\"date\":{\"type\":\"string\",\"format\":\"date\"}}}",
      "schemas/names.json","{"+DIALECT+"\"$defs\":{\"name\":{\"$ref\":\"urn:gewu:wp01:schema:nonempty-string:1\"}}}"));
    assertEquals("VALID",validator().validate(index,"schemas/config.json","{\"name\":\"value\",\"date\":\"not-a-date\"}",context()).status());
    assertEquals("INVALID",validator().validate(index,"schemas/config.json","{\"name\":\"\"}",context()).status());
  }
  @Test void profileAndExternalReferencesCannotBeBypassedAtPreview() throws Exception {
    for(String ref:List.of("https://127.0.0.1:9/private","file:///private","../private.json")) {
      var index=files(Map.of("schemas/config.json","{"+DIALECT+"\"$ref\":\""+ref+"\"}"));
      assertThrows(ValidationFailure.class,()->validator().validate(index,"schemas/config.json","{}",context()));
    }
    var unknown=files(Map.of("schemas/config.json","{"+DIALECT+"\"unevaluatedProperties\":false}"));
    assertThrows(ValidationFailure.class,()->validator().validate(unknown,"schemas/config.json","{}",context()));
  }
  @Test void duplicateJsonOversizeCancellationAndEvaluationLimitNeverReturnValid() throws Exception {
    var index=files(Map.of("schemas/config.json","{"+DIALECT+"\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}}}"));
    for(String config:List.of("{\"a\":1,\"a\":2}","{\"a\":\""+"x".repeat(65536)+"\"}","{} {}"))
      assertThrows(ValidationFailure.class,()->validator().validate(index,"schemas/config.json",config,context()));
    assertThrows(ValidationFailure.class,()->new SchemaConfigurationValidator(ValidationProfile.defaults(),1).validate(index,"schemas/config.json","{\"a\":\"value\"}",context()));
    assertThrows(RuntimeException.class,()->validator().validate(index,"schemas/config.json","{}",new ValidationContext(new Identity("cancel"),temp,()->true)));
  }
}
