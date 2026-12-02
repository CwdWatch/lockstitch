package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.Random;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

/** A small, deterministic class-file program used as an independent transformation oracle. */
record GeneratedProgram(int seed, String internalName, byte[] bytes) {
    static GeneratedProgram create(int seed) {
        String suffix = String.format("%08x", seed);
        String name = "lockstitch/generated/P" + suffix;
        var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, name, null, "java/lang/Object", null);
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "value", "I", null, null).visitEnd();
        constructor(cw, name);
        intExpression(cw, seed);
        longExpression(cw, seed);
        intShifts(cw);
        longShifts(cw);
        narrow(cw);
        diamond(cw);
        loop(cw, seed);
        helper(cw, name);
        calls(cw, name);
        recurse(cw, name);
        tryCatch(cw);
        array(cw, seed);
        construct(cw, name);
        concat(cw);
        constants(cw);
        cw.visitEnd();
        return new GeneratedProgram(seed, name, cw.toByteArray());
    }

    String binaryName() {
        return internalName.replace('/', '.');
    }

    private static MethodVisitor method(ClassWriter cw, int access, String name, String desc) {
        MethodVisitor mv = cw.visitMethod(access, name, desc, null, null);
        mv.visitCode();
        return mv;
    }

    private static void end(MethodVisitor mv) {
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void pushInt(MethodVisitor mv, int value) {
        if (value >= -1 && value <= 5) mv.visitInsn(ICONST_0 + value);
        else if (value == (byte) value) mv.visitIntInsn(BIPUSH, value);
        else if (value == (short) value) mv.visitIntInsn(SIPUSH, value);
        else mv.visitLdcInsn(value);
    }

    private static void constructor(ClassWriter cw, String owner) {
        MethodVisitor mv = method(cw, ACC_PUBLIC, "<init>", "(I)V");
        mv.visitVarInsn(ALOAD, 0);
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitFieldInsn(PUTFIELD, owner, "value", "I");
        mv.visitInsn(RETURN);
        end(mv);
    }

    private static void intExpression(ClassWriter cw, int seed) {
        Random random = new Random(seed * 0x9E3779B9L);
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "intExpr", "(II)I");
        mv.visitVarInsn(ILOAD, 0);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitInsn(IADD);
        pushInt(mv, random.nextInt());
        mv.visitInsn(IXOR);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(ISUB);
        pushInt(mv, random.nextInt() | 1);
        mv.visitInsn(IMUL);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitInsn(IAND);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(IOR);
        mv.visitInsn(INEG);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void longExpression(ClassWriter cw, int seed) {
        Random random = new Random(seed ^ 0xD1B54A32D192ED03L);
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "longExpr", "(JJ)J");
        mv.visitVarInsn(LLOAD, 0);
        mv.visitVarInsn(LLOAD, 2);
        mv.visitInsn(LADD);
        mv.visitLdcInsn(random.nextLong());
        mv.visitInsn(LXOR);
        mv.visitVarInsn(LLOAD, 0);
        mv.visitInsn(LSUB);
        mv.visitLdcInsn(random.nextLong() | 1L);
        mv.visitInsn(LMUL);
        mv.visitVarInsn(LLOAD, 2);
        mv.visitInsn(LAND);
        mv.visitVarInsn(LLOAD, 0);
        mv.visitInsn(LOR);
        mv.visitInsn(LNEG);
        mv.visitInsn(LRETURN);
        end(mv);
    }

    private static void intShifts(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "intShifts", "(I)I");
        mv.visitInsn(ICONST_0);
        int[] counts = {0, 31, 32, 63, 64, -1};
        for (int i = 0; i < counts.length; i++) {
            mv.visitVarInsn(ILOAD, 0);
            pushInt(mv, counts[i]);
            mv.visitInsn(switch (i % 3) { case 0 -> ISHL; case 1 -> ISHR; default -> IUSHR; });
            mv.visitInsn(IXOR);
        }
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void longShifts(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "longShifts", "(J)J");
        mv.visitInsn(LCONST_0);
        int[] counts = {0, 31, 32, 63, 64, -1};
        for (int i = 0; i < counts.length; i++) {
            mv.visitVarInsn(LLOAD, 0);
            pushInt(mv, counts[i]);
            mv.visitInsn(switch (i % 3) { case 0 -> LSHL; case 1 -> LSHR; default -> LUSHR; });
            mv.visitInsn(LXOR);
        }
        mv.visitInsn(LRETURN);
        end(mv);
    }

    private static void narrow(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "narrow", "(I)I");
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(I2B);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(I2S);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(I2C);
        mv.visitInsn(IXOR);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(I2L);
        mv.visitInsn(L2I);
        mv.visitInsn(IADD);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void diamond(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "diamond", "(II)I");
        var lesser = new org.objectweb.asm.Label();
        var join = new org.objectweb.asm.Label();
        mv.visitVarInsn(ILOAD, 0);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitJumpInsn(IF_ICMPLT, lesser);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitInsn(ISUB);
        mv.visitJumpInsn(GOTO, join);
        mv.visitLabel(lesser);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(ISUB);
        mv.visitLabel(join);
        mv.visitFrame(F_SAME1, 0, null, 1, new Object[]{INTEGER});
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void loop(ClassWriter cw, int seed) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "loop", "(I)I");
        mv.visitLdcInsn(seed);
        mv.visitVarInsn(ISTORE, 1);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 2);
        var test = new org.objectweb.asm.Label();
        var done = new org.objectweb.asm.Label();
        mv.visitLabel(test);
        mv.visitFrame(F_APPEND, 2, new Object[]{INTEGER, INTEGER}, 0, null);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitVarInsn(ILOAD, 0);
        pushInt(mv, 15);
        mv.visitInsn(IAND);
        mv.visitJumpInsn(IF_ICMPGE, done);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, 1);
        mv.visitIincInsn(2, 1);
        mv.visitJumpInsn(GOTO, test);
        mv.visitLabel(done);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void helper(ClassWriter cw, String owner) {
        MethodVisitor mv = method(cw, ACC_PRIVATE | ACC_STATIC, "helper", "(II)I");
        mv.visitVarInsn(ILOAD, 0);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitInsn(IMUL);
        pushInt(mv, 0x55555555);
        mv.visitInsn(IXOR);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void calls(ClassWriter cw, String owner) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "calls", "(II)I");
        mv.visitVarInsn(ILOAD, 0);
        mv.visitVarInsn(ILOAD, 1);
        mv.visitMethodInsn(INVOKESTATIC, owner, "helper", "(II)I", false);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(IADD);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void recurse(ClassWriter cw, String owner) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "recurse", "(I)I");
        mv.visitVarInsn(ILOAD, 0);
        pushInt(mv, 7);
        mv.visitInsn(IAND);
        mv.visitMethodInsn(INVOKESTATIC, owner, "rec", "(I)I", false);
        mv.visitInsn(IRETURN);
        end(mv);

        mv = method(cw, ACC_PRIVATE | ACC_STATIC, "rec", "(I)I");
        var recursive = new org.objectweb.asm.Label();
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(ICONST_1);
        mv.visitJumpInsn(IF_ICMPGT, recursive);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(IRETURN);
        mv.visitLabel(recursive);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(ISUB);
        mv.visitMethodInsn(INVOKESTATIC, owner, "rec", "(I)I", false);
        mv.visitInsn(IADD);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void tryCatch(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "tryCatch", "(I)I");
        var start = new org.objectweb.asm.Label();
        var end = new org.objectweb.asm.Label();
        var handler = new org.objectweb.asm.Label();
        mv.visitTryCatchBlock(start, end, handler, "java/lang/ArithmeticException");
        mv.visitLabel(start);
        pushInt(mv, 100);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(IDIV);
        mv.visitLabel(end);
        mv.visitInsn(IRETURN);
        mv.visitLabel(handler);
        mv.visitFrame(F_SAME1, 0, null, 1, new Object[]{"java/lang/ArithmeticException"});
        mv.visitVarInsn(ASTORE, 1);
        pushInt(mv, 0x12345678);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void array(ClassWriter cw, int seed) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "arrayAt", "(I)I");
        mv.visitInsn(ICONST_2);
        mv.visitIntInsn(NEWARRAY, T_INT);
        mv.visitVarInsn(ASTORE, 1);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitInsn(ICONST_0);
        mv.visitLdcInsn(seed);
        mv.visitInsn(IASTORE);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitInsn(ICONST_1);
        mv.visitLdcInsn(~seed);
        mv.visitInsn(IASTORE);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitInsn(IALOAD);
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void construct(ClassWriter cw, String owner) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "construct", "(I)I");
        mv.visitTypeInsn(NEW, owner);
        mv.visitInsn(DUP);
        mv.visitVarInsn(ILOAD, 0);
        mv.visitMethodInsn(INVOKESPECIAL, owner, "<init>", "(I)V", false);
        mv.visitFieldInsn(GETFIELD, owner, "value", "I");
        mv.visitInsn(IRETURN);
        end(mv);
    }

    private static void concat(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "concat", "(I)Ljava/lang/String;");
        mv.visitVarInsn(ILOAD, 0);
        Handle bootstrap = new Handle(H_INVOKESTATIC, "java/lang/invoke/StringConcatFactory",
                "makeConcatWithConstants",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
                false);
        mv.visitInvokeDynamicInsn("makeConcatWithConstants", "(I)Ljava/lang/String;", bootstrap, "value=\u0001");
        mv.visitInsn(ARETURN);
        end(mv);
    }

    private static void constants(ClassWriter cw) {
        MethodVisitor mv = method(cw, ACC_PUBLIC | ACC_STATIC, "constants", "(I)I");
        mv.visitVarInsn(ILOAD, 0);
        int[] values = {0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE,
                0x55555555, 0xAAAAAAAA, 0x12345678};
        for (int value : values) {
            pushInt(mv, value);
            mv.visitInsn(IXOR);
        }
        mv.visitInsn(IRETURN);
        end(mv);
    }
}
