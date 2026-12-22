import java.io.BufferedWriter;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.List;
import jdk.internal.org.objectweb.asm.*;

/** 仅供 JDK 17 隔离复测。记录 Reader 二次核源后即将交给执行器的非空批，不提交消费位置。 */
public final class PointIntakeProbe {
  private static BufferedWriter log;

  public static void premain(String file, Instrumentation instrumentation) throws Exception {
    log = Files.newBufferedWriter(Path.of(file));
    instrumentation.addTransformer(new ClassFileTransformer() {
      @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                        ProtectionDomain domain, byte[] original) {
        if (!"io/gewu/platform/control/ingress/KafkaAcquisitionSource$Reader".equals(name)) return null;
        var input = new ClassReader(original);
        var output = new ClassWriter(input, ClassWriter.COMPUTE_MAXS);
        input.accept(new ClassVisitor(Opcodes.ASM8, output) {
          @Override public MethodVisitor visitMethod(int flags, String method, String descriptor,
                                                      String signature, String[] exceptions) {
            var visitor = super.visitMethod(flags, method, descriptor, signature, exceptions);
            if (!method.equals("sample") ||
                !descriptor.equals("(Ljava/lang/String;Ljava/lang/String;IJ)Ljava/util/List;")) return visitor;
            return new MethodVisitor(Opcodes.ASM8, visitor) {
              @Override public void visitInsn(int opcode) {
                if (opcode == Opcodes.ARETURN) {
                  super.visitInsn(Opcodes.DUP);
                  super.visitVarInsn(Opcodes.ALOAD, 1);
                  super.visitVarInsn(Opcodes.ALOAD, 2);
                  super.visitMethodInsn(Opcodes.INVOKESTATIC, "PointIntakeProbe", "record",
                      "(Ljava/util/List;Ljava/lang/String;Ljava/lang/String;)V", false);
                }
                super.visitInsn(opcode);
              }
            };
          }
        }, 0);
        return output.toByteArray();
      }
    });
  }

  // 只写来源身份、分区、实际偏移。采集异常作废整轮，禁止从已提交帧补造取数记录。
  public static synchronized void record(List<?> batch, String topic, String source) throws Exception {
    if (batch.isEmpty()) return;
    var sample = batch.get(0).getClass();
    var partition = sample.getMethod("partition");
    var position = sample.getMethod("position");
    var line = new StringBuilder(topic).append(' ').append(source);
    for (var item : batch) {
      line.append(' ').append(partition.invoke(item)).append('/').append(position.invoke(item));
    }
    log.write(line.append('\n').toString());
    log.flush();
  }
}
