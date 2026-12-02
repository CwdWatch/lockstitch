package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;

/** Generates one package-adjacent holder and bounded data fillers for an encrypted VM program. */
final class VmProgram {
    private VmProgram() {}

    static final String INVOKE_DESC = "(I[JJ)J";
    private static final String EXEC_DESC = "([BI[JJ)J";
    /** At most about 9 KiB of bytecode per filler method. */
    static final int FILL_BYTES = 1_000;
    /** Keeps every initializer below about 32 KiB, even at the byte-array size limit. */
    private static final int FILLS_PER_CLASS = 512;

    private static int partCount(int codeLength) {
        return (int) (((long) codeLength + FILL_BYTES - 1) / FILL_BYTES);
    }

    static int dataClassCount(int codeLength) {
        int remaining = Math.max(0, partCount(codeLength) - FILLS_PER_CLASS);
        return (remaining + FILLS_PER_CLASS - 1) / FILLS_PER_CLASS;
    }

    static Map<String, byte[]> generate(String name, List<String> dataNames, byte[] code,
            String runtime, String exec) {
        if (dataNames.size() != dataClassCount(code.length)) throw new IllegalArgumentException("wrong data class count");
        var classes = new LinkedHashMap<String, byte[]>();
        classes.put(name, companion(name, dataNames, code, runtime, exec));
        for (int data = 0; data < dataNames.size(); data++) {
            classes.put(dataNames.get(data), data(dataNames.get(data), data, code));
        }
        return classes;
    }

    private static byte[] companion(String name, List<String> dataNames, byte[] code,
            String runtime, String exec) {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_FINAL | ACC_SUPER | ACC_SYNTHETIC, name, null, "java/lang/Object", null);
        writer.visitField(ACC_PRIVATE | ACC_STATIC | ACC_FINAL, "CODE", "[B", null, null).visitEnd();

        MethodVisitor init = writer.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null);
        init.visitCode();
        pushInt(init, code.length);
        init.visitIntInsn(NEWARRAY, T_BYTE);
        init.visitFieldInsn(PUTSTATIC, name, "CODE", "[B");
        int localParts = Math.min(partCount(code.length), FILLS_PER_CLASS);
        for (int part = 0; part < localParts; part++) {
            init.visitFieldInsn(GETSTATIC, name, "CODE", "[B");
            pushInt(init, part * FILL_BYTES);
            init.visitMethodInsn(INVOKESTATIC, name, fillName(part), "([BI)V", false);
        }
        for (String dataName : dataNames) {
            init.visitFieldInsn(GETSTATIC, name, "CODE", "[B");
            init.visitMethodInsn(INVOKESTATIC, dataName, "fill", "([B)V", false);
        }
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        for (int part = 0; part < localParts; part++) addFiller(writer, name, part, part, code);

        MethodVisitor invoke = writer.visitMethod(ACC_STATIC | ACC_SYNTHETIC, "invoke", INVOKE_DESC, null, null);
        invoke.visitCode();
        invoke.visitFieldInsn(GETSTATIC, name, "CODE", "[B");
        invoke.visitVarInsn(ILOAD, 0);
        invoke.visitVarInsn(ALOAD, 1);
        invoke.visitVarInsn(LLOAD, 2);
        invoke.visitMethodInsn(INVOKESTATIC, runtime, exec, EXEC_DESC, false);
        invoke.visitInsn(LRETURN);
        invoke.visitMaxs(0, 0);
        invoke.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] data(String name, int dataIndex, byte[] code) {
        int firstPart = (dataIndex + 1) * FILLS_PER_CLASS;
        int lastPart = Math.min(partCount(code.length), firstPart + FILLS_PER_CLASS);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_FINAL | ACC_SUPER | ACC_SYNTHETIC, name, null, "java/lang/Object", null);

        MethodVisitor dispatch = writer.visitMethod(ACC_STATIC | ACC_SYNTHETIC, "fill", "([B)V", null, null);
        dispatch.visitCode();
        for (int part = firstPart; part < lastPart; part++) {
            dispatch.visitVarInsn(ALOAD, 0);
            pushInt(dispatch, part * FILL_BYTES);
            dispatch.visitMethodInsn(INVOKESTATIC, name, fillName(part - firstPart), "([BI)V", false);
        }
        dispatch.visitInsn(RETURN);
        dispatch.visitMaxs(0, 0);
        dispatch.visitEnd();

        for (int part = firstPart; part < lastPart; part++) {
            addFiller(writer, name, part - firstPart, part, code);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void addFiller(ClassWriter writer, String owner, int localPart, int globalPart, byte[] code) {
        int from = globalPart * FILL_BYTES, to = Math.min(code.length, from + FILL_BYTES);
        MethodVisitor fill = writer.visitMethod(ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC,
                fillName(localPart), "([BI)V", null, null);
        fill.visitCode();
        for (int i = from; i < to; i++) {
            fill.visitVarInsn(ALOAD, 0);
            fill.visitVarInsn(ILOAD, 1);
            pushInt(fill, i - from);
            fill.visitInsn(IADD);
            pushInt(fill, code[i]);
            fill.visitInsn(BASTORE);
        }
        fill.visitInsn(RETURN);
        fill.visitMaxs(0, 0);
        fill.visitEnd();
    }

    private static String fillName(int part) {
        return "f" + Integer.toString(part, 36);
    }

    private static void pushInt(MethodVisitor method, int value) {
        if (value >= -1 && value <= 5) method.visitInsn(ICONST_0 + value);
        else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) method.visitIntInsn(BIPUSH, value);
        else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) method.visitIntInsn(SIPUSH, value);
        else method.visitLdcInsn(value);
    }
}
