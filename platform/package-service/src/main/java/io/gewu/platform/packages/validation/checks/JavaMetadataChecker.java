package io.gewu.platform.packages.validation.checks;

import io.gewu.platform.contracts.Manifest;
import io.gewu.platform.packages.validation.*;
import io.gewu.platform.packages.validation.StaticValidationResult.ClassFact;
import io.gewu.platform.packages.validation.archive.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;

/** Reads bytes only. No classloader, reflection, instantiation, linking or bytecode execution. */
public final class JavaMetadataChecker {
  public List<ClassFact> check(
      ArchiveIndex outer,
      Manifest manifest,
      List<String> jars,
      Workspace workspace,
      Budget budget,
      ValidationContext context)
      throws IOException {
    if (jars.size() > budget.profile.jars())
      throw ValidationFailure.of("JAR_LIMIT", null, "Too many private JARs");
    var classes = new LinkedHashMap<String, ClassFact>();
    var reader = new ArchiveReader();
    for (String jar : jars) {
      context.checkCancelled();
      var index = reader.read(outer.requireFile(jar).content(), workspace, budget, context);
      for (var e : index.entries().values()) {
        context.checkCancelled();
        String name = e.name(), lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("boot-inf/")
            || lower.startsWith("web-inf/")
            || lower.startsWith("meta-inf/versions/")
            || lower.endsWith(".jar")
            || lower.endsWith(".dll")
            || lower.endsWith(".so")
            || lower.endsWith(".dylib")
            || lower.endsWith(".jnilib")
            || lower.endsWith(".exe"))
          throw ValidationFailure.of(
              "JAR_FORMAT", jar, "Nested/fat/multi-release/native JAR content is not admitted");
        if (e.directory()) continue;
        if (name.equalsIgnoreCase("META-INF/MANIFEST.MF")) {
          if (!name.equals("META-INF/MANIFEST.MF"))
            throw ValidationFailure.of(
                "JAR_MANIFEST",
                jar,
                "JAR manifest must use canonical META-INF/MANIFEST.MF spelling");
          if (e.bytes() > budget.profile.jsonBytes())
            throw ValidationFailure.of("JAR_MANIFEST_LIMIT", jar, "JAR manifest too large");
          try (var in = Files.newInputStream(e.content())) {
            var a = new java.util.jar.Manifest(in).getMainAttributes();
            for (String key :
                List.of(
                    "Class-Path",
                    "Premain-Class",
                    "Agent-Class",
                    "Launcher-Agent-Class",
                    "Boot-Class-Path",
                    "Multi-Release",
                    "Spring-Boot-Version"))
              if (a.getValue(key) != null)
                throw ValidationFailure.of(
                    "JAR_MANIFEST",
                    jar,
                    "Agent, cross-JAR path, multi-release or executable packaging declaration is"
                        + " not admitted");
          }
        }
        if (!name.endsWith(".class")) continue;
        if (name.equals("module-info.class")
            || name.startsWith("java/")
            || name.startsWith("javax/")
            || name.startsWith("jdk/")
            || name.startsWith("sun/")
            || name.startsWith("io/gewu/platform/"))
          throw ValidationFailure.of(
              "RESERVED_CLASS",
              jar,
              "Module descriptors or host/SDK reserved classes must not be packaged");
        if (e.bytes() > budget.profile.classBytes())
          throw ValidationFailure.of("CLASS_LIMIT", jar, "Class byte budget exceeded");
        byte[] bytes = Files.readAllBytes(e.content());
        if (bytes.length < 10
            || bytes[0] != (byte) 0xca
            || bytes[1] != (byte) 0xfe
            || bytes[2] != (byte) 0xba
            || bytes[3] != (byte) 0xbe)
          throw ValidationFailure.of("CLASS_INVALID", jar, "Invalid class header");
        int major = ((bytes[6] & 255) << 8) | (bytes[7] & 255),
            minor = ((bytes[4] & 255) << 8) | (bytes[5] & 255);
        if (major < 45 || major > 61 || (minor != 0 && !(major == 45 && minor <= 3)))
          throw ValidationFailure.of(
              "JAVA_VERSION", jar, "Class is outside non-preview Java 17 bytecode range");
        try {
          var visitor = new MetadataVisitor(jar, major);
          new ClassReader(bytes)
              .accept(
                  visitor,
                  ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
          ClassFact fact = visitor.fact();
          if (!name.equals(visitor.internalName + ".class"))
            throw ValidationFailure.of(
                "CLASS_PATH", jar, "Class internal name differs from entry path");
          if (classes.putIfAbsent(fact.className(), fact) != null)
            throw ValidationFailure.of(
                "DUPLICATE_CLASS", jar, "Class appears in more than one declared JAR");
        } catch (ValidationFailure e1) {
          throw e1;
        } catch (RuntimeException e1) {
          throw ValidationFailure.of(
              "CLASS_INVALID", jar, "Malformed or unsupported class metadata");
        }
      }
    }
    var primary = List.of(manifest.backend().plannerClass(), manifest.backend().factoryClass());
    var declared = new LinkedHashSet<>(primary);
    manifest.backend().codecs().forEach(c -> declared.add(c.implementationClass()));
    manifest.backend().asyncOperations().forEach(op -> declared.add(op.implementationClass()));
    for (String name : declared) {
      var fact = classes.get(name);
      if (fact == null || (primary.contains(name) && !fact.jar().equals(manifest.backend().entryJar().value())))
        throw ValidationFailure.of(
            "ENTRY_CLASS_MISSING",
            manifest.backend().entryJar().value(),
            "Explicit entry class must exist in its declared JAR scope");
      if ((fact.access() & Opcodes.ACC_PUBLIC) == 0
          || (fact.access()
                  & (Opcodes.ACC_ABSTRACT
                      | Opcodes.ACC_INTERFACE
                      | Opcodes.ACC_ENUM
                      | Opcodes.ACC_ANNOTATION))
              != 0
          || !fact.publicNoArgConstructor())
        throw ValidationFailure.of(
            "ENTRY_CLASS_SHAPE",
            manifest.backend().entryJar().value(),
            "Entry requires a public concrete class and public no-arg constructor");
    }
    return List.copyOf(classes.values());
  }

  private static final class MetadataVisitor extends ClassVisitor {
    final String jar;
    final int major;
    String name, superName, internalName;
    int access;
    List<String> interfaces = List.of();
    List<String> methods = new ArrayList<>();
    boolean constructor;

    MetadataVisitor(String jar, int major) {
      super(Opcodes.ASM9);
      this.jar = jar;
      this.major = major;
    }

    public void visit(
        int version,
        int access,
        String name,
        String signature,
        String superName,
        String[] interfaces) {
      if (name.indexOf('.') >= 0 || name.indexOf(';') >= 0 || name.indexOf('[') >= 0)
        throw ValidationFailure.of("CLASS_INVALID", jar, "Illegal class internal name");
      this.internalName = name;
      this.name = name.replace('/', '.');
      this.access = access;
      this.superName = superName;
      this.interfaces = interfaces == null ? List.of() : List.of(interfaces);
    }

    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      Type.getMethodType(descriptor);
      if ((access & Opcodes.ACC_NATIVE) != 0)
        throw ValidationFailure.of("NATIVE_METHOD", jar, "Native methods are not admitted");
      if ((access & Opcodes.ACC_PUBLIC) != 0) {
        methods.add(name + descriptor);
        if (name.equals("<init>") && descriptor.equals("()V")) constructor = true;
      }
      return null;
    }

    ClassFact fact() {
      return new ClassFact(jar, name, major, access, superName, interfaces, methods, constructor);
    }
  }
}
