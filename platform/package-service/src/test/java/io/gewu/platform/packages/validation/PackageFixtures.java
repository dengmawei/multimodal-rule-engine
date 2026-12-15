package io.gewu.platform.packages.validation;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.commons.compress.archivers.zip.*;
import org.objectweb.asm.*;

/** Real material generator; no checker is mocked and no plugin is loaded. */
final class PackageFixtures {
  static final String MANIFEST =
      """
{"packageFormatVersion":"1.1-candidate","packageId":"example-test","packageVersion":"0.1.0",
 "operatorType":"example.test.counter","definition":"definition.json","configSchema":"schemas/config.schema.json",
 "compatibility":{"backendSdkMajor":1,"frontendBridgeMajor":1,"javaRelease":17,"contractProfile":"wp01-candidate-1"},
 "requiredCapabilities":[],"providedCapabilities":[],
 "backend":{"mode":"java-plugin","entryJar":"backend/operator.jar","dependencyDirectory":"backend/lib","plannerClass":"example.Planner","factoryClass":"example.Factory"},
 "frontend":{"mode":"iframe","entry":"frontend/index.html","requestedCapabilities":["config.validate"]}}
""";
  static final String SCHEMA =
      """
      {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
       "properties":{"count":{"type":"integer","minimum":0}},"additionalProperties":false}
      """;

  static byte[] text(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  static LinkedHashMap<String, byte[]> valid() throws IOException {
    var m = new LinkedHashMap<String, byte[]>();
    m.put("manifest.json", text(MANIFEST));
    m.put("definition.json", text("{\"operatorType\":\"example.test.counter\"}"));
    m.put("schemas/config.schema.json", text(SCHEMA));
    m.put("frontend/index.html", text("<!doctype html><html><body>Configuration</body></html>"));
    m.put(
        "backend/operator.jar",
        jar(
            Map.of(
                "example/Planner.class", clazz("example/Planner", 61),
                "example/Factory.class", clazz("example/Factory", 61))));
    return m;
  }

  static byte[] clazz(String name, int version) {
    var w = new ClassWriter(0);
    w.visit(version, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
    var c = w.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    c.visitCode();
    c.visitVarInsn(Opcodes.ALOAD, 0);
    c.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    c.visitInsn(Opcodes.RETURN);
    c.visitMaxs(1, 1);
    c.visitEnd();
    // Execution would mutate a host property: validation must never execute this.
    var s = w.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
    s.visitCode();
    s.visitLdcInsn("gewu.t03.plugin.executed");
    s.visitLdcInsn("yes");
    s.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "java/lang/System",
        "setProperty",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        false);
    s.visitInsn(Opcodes.POP);
    s.visitInsn(Opcodes.RETURN);
    s.visitMaxs(2, 0);
    s.visitEnd();
    w.visitEnd();
    return w.toByteArray();
  }

  static byte[] jar(Map<String, byte[]> files) throws IOException {
    return zip(files);
  }

  static byte[] zip(Map<String, byte[]> files) throws IOException {
    var entries = new ArrayList<Map.Entry<String, byte[]>>(files.entrySet());
    return zipEntries(entries, null);
  }

  static byte[] zipEntries(List<Map.Entry<String, byte[]>> files, String symlink)
      throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var z = new ZipArchiveOutputStream(bytes)) {
      z.setUseZip64(Zip64Mode.Never);
      for (var f : files) {
        // FAT-mode constructors normalize backslashes; retain deliberately hostile raw names.
        var e =
            new ZipArchiveEntry("placeholder") {
              {
                setPlatform(PLATFORM_UNIX);
                setName(f.getKey());
              }
            };
        e.setTime(0);
        if (f.getKey().equals(symlink)) e.setUnixMode(0120777);
        z.putArchiveEntry(e);
        z.write(f.getValue());
        z.closeArchiveEntry();
      }
    }
    return bytes.toByteArray();
  }
}
