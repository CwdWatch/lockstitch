package lockstitch;

import java.util.Arrays;

/**
 * Template of the stack VM interpreter. Lowering encodes streams for it; {@link VmRuntime} turns
 * it into a per-build class (permuted opcodes, seeded constants, MBA variants, decoy handlers).
 *
 * Stream format: opcode byte, then a 4-byte little-endian operand for operand ops (8 bytes for
 * PUSHL). ENTER packs the local count in its low 16 bits and operand reserve in its high 16 bits.
 * Every opcode byte and operand is xored with the rolling key rk, which is updated after
 * each handler from the decoded opcode and operand. Jump and call targets, and method entries,
 * restart rk from {@link #at}; RET restores the key saved by CALL.
 */
public final class StackVm {
    public static final int NOP = 0, PUSH = 1, POP = 2, DUP = 3, LOAD = 4, STORE = 5,
            ADD = 6, SUB = 7, MUL = 8, AND = 9, OR = 10, XOR = 11,
            SHL = 12, SHR = 13, USHR = 14, EQ = 15, LT = 16, GT = 17,
            JMP = 18, JZ = 19, JNZ = 20, CALL = 21, RET = 22, HALT = 23, ENTER = 24,
            SEXT = 25, ISHL = 26, ISHR = 27, IUSHR = 28, PUSHL = 29,
            /** Handlers that real streams never use; copied many times into generated interpreters. */
            DECOY0 = 30, PLAIN_DECOYS = 8, DECOYS = 12, OPS = DECOY0 + DECOYS;

    // Replaced by seeded values in generated interpreters; Lowering passes the same values explicitly.
    static final long G = 0x9E3779B97F4A7C15L, M1 = 0xBF58476D1CE4E5B9L, M2 = 0x94D049BB133111EBL;

    static boolean hasOperand(int op) {
        return switch (op) {
            case PUSH, PUSHL, LOAD, STORE, JMP, JZ, JNZ, CALL, RET, ENTER, SEXT -> true;
            default -> op >= DECOY0;
        };
    }

    static int size(int op) {
        return op == PUSHL ? 9 : hasOperand(op) ? 5 : 1;
    }

    // Placeholders: generated interpreters call seeded MBA variants instead.
    static int X(int a, int b) { return a ^ b; }
    static long XL(long a, long b) { return a ^ b; }
    /** Opaque predicate, true for all inputs. */
    static boolean T(long x, long y) { return ((x * (x + 1)) & 1) == 0; }

    // Variants of the placeholders. All are exact identities over 32/64-bit wraparound arithmetic.
    static int x0(int a, int b) { return (a | b) - (a & b); }
    static int x1(int a, int b) { return a + b - ((a & b) << 1); }
    static int x2(int a, int b) { return (a & ~b) | (~a & b); }
    static int x3(int a, int b) { return (a | b) & ~(a & b); }
    static long l0(long a, long b) { return (a | b) - (a & b); }
    static long l1(long a, long b) { return a + b - ((a & b) << 1); }
    static long l2(long a, long b) { return (a & ~b) | (~a & b); }
    static long l3(long a, long b) { return (a | b) & ~(a & b); }

    /** x(x+1) is even. */
    static boolean t0(long x, long y) { return (((x * (x + 1)) | (y * (y + 1))) & 1) == 0; }
    /** Squares are 0, 1 or 4 mod 8. */
    static boolean t1(long x, long y) {
        int r = (int) (x * x) & 7;
        return r == 0 || r == 1 || r == 4;
    }
    /** 3 divides z^3 - z; z < 2^16 keeps the arithmetic exact. */
    static boolean t2(long x, long y) {
        long z = x & 0xFFFF;
        return (z * z * z - z) % 3 == 0;
    }
    /** x^2 = 7y^2 - 1 has no solution mod 8 (7y^2 - 1 is 7, 6 or 3), so none mod 2^64. */
    static boolean t3(long x, long y) { return x * x != 7 * y * y - 1; }
    /** Odd stays odd through xor-left-shift, odd multiplication and adding an even value. */
    static boolean t4(long x, long y) {
        long z = x | 1;
        z ^= z << 13;
        z *= 0x2545F4914F6CDD1DL;
        z += z << 5;
        z ^= z << 7;
        return (z & 1) == 1;
    }
    static boolean t5(long x, long y) { return ((x | y) + (x & y)) - (x + y) == 0; }
    static boolean t6(long x, long y) { return (x ^ y) + ((x & y) << 1) == x + y; }
    static boolean t7(long x, long y) { return ((x ^ y) | (x & y)) == (x | y); }

    // Placeholders for calls from call-shaped decoy handlers; generators retarget them to real methods.
    static int cI(int a) { return a; }
    static int cII(int a, int b) { return a + b; }
    static long cJ(long a) { return a; }
    static long cJJ(long a, long b) { return a + b; }

    static long fin(long z, long m1, long m2) {
        z = XL(z, z >>> 30) * m1;
        z = XL(z, z >>> 27) * m2;
        return XL(z, z >>> 31);
    }

    /** Key at a jump target, call target or method entry. */
    static long at(long seed, int pc, long g, long m1, long m2) {
        return fin(XL(seed, (pc + 1L) * g), m1, m2);
    }

    /** Key after a handler: depends on the key, the opcode byte and the decoded operand. */
    static long step(long rk, int p, long v, long g, long m1, long m2) {
        return fin(XL(rk, v) + (p + 1L) * g, m1, m2);
    }

    static int i4(byte[] c, int p) {
        return (c[p] & 0xFF) | (c[p + 1] & 0xFF) << 8 | (c[p + 2] & 0xFF) << 16 | (c[p + 3] & 0xFF) << 24;
    }

    private static int oneMore(int index) {
        if (index < 0 || index >= Integer.MAX_VALUE - 8) throw new IllegalStateException("VM stack overflow");
        return index + 1;
    }

    private static int grownLength(int current, int needed) {
        if (needed < 0 || needed > Integer.MAX_VALUE - 8) throw new IllegalStateException("VM stack overflow");
        int next = Math.max(16, current);
        while (next < needed) {
            long grown = next + (next >> 1) + 1L;
            next = (int) Math.min(Integer.MAX_VALUE - 8L, grown);
            if (next < needed && next == Integer.MAX_VALUE - 8) throw new IllegalStateException("VM stack overflow");
        }
        return next;
    }

    private static long[] values(long[] values, int needed) {
        return needed <= values.length ? values : Arrays.copyOf(values, grownLength(values.length, needed));
    }

    private static int[] frames(int[] frames, int needed) {
        return needed <= frames.length ? frames : Arrays.copyOf(frames, grownLength(frames.length, needed));
    }

    private static long[] frames(long[] frames, int needed) {
        return needed <= frames.length ? frames : Arrays.copyOf(frames, grownLength(frames.length, needed));
    }

    /** Entry point for lowered method bodies. Arguments sit below the frame, as for CALL. */
    public static long exec(byte[] code, int entry, long[] args, long seed) {
        long[] stack = new long[grownLength(0, args.length)];
        int[] retPcs = new int[16], savedFps = new int[16];
        long[] savedKeys = new long[16];
        System.arraycopy(args, 0, stack, 0, args.length);
        int pc = X(entry, (int) (seed >>> 32));
        int sp = args.length, fp = sp, csp = 0;
        long rk = at(seed, pc, G, M1, M2);
        int v;
        long w;
        while (true) {
            int p = X(code[pc++] & 0xFF, (int) rk) & 0xFF;
            switch (p) {
                case NOP: rk = step(rk, p, 0L, G, M1, M2); break;
                case PUSH:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack = values(stack, oneMore(sp));
                    stack[sp++] = v;
                    if (!T(stack[sp - 1], rk)) sp = (int) rk;
                    rk = step(rk, p, v, G, M1, M2); break;
                case PUSHL:
                    v = X(i4(code, pc), (int) (rk >>> 32));
                    w = (long) X(i4(code, pc + 4), (int) (rk >>> 16)) << 32 | (v & 0xFFFFFFFFL); pc += 8;
                    stack = values(stack, oneMore(sp));
                    stack[sp++] = w;
                    rk = step(rk, p, w, G, M1, M2); break;
                case POP: sp--; rk = step(rk, p, 0L, G, M1, M2); break;
                case DUP: stack = values(stack, oneMore(sp)); stack[sp] = stack[sp - 1]; sp++; rk = step(rk, p, 0L, G, M1, M2); break;
                case LOAD:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack = values(stack, oneMore(sp));
                    stack[sp++] = stack[fp + v];
                    if (!T(stack[sp - 1], rk)) fp = (int) rk;
                    rk = step(rk, p, v, G, M1, M2); break;
                case STORE:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[fp + v] = stack[--sp];
                    rk = step(rk, p, v, G, M1, M2); break;

                case ADD:
                    sp--; stack[sp - 1] += stack[sp];
                    if (!T(stack[sp - 1], rk)) sp = (int) rk;
                    rk = step(rk, p, 0L, G, M1, M2); break;
                case SUB: sp--; stack[sp - 1] -= stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case MUL:
                    sp--; stack[sp - 1] *= stack[sp];
                    if (!T(stack[sp - 1], rk)) pc = sp;
                    rk = step(rk, p, 0L, G, M1, M2); break;
                case AND: sp--; stack[sp - 1] &= stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case OR: sp--; stack[sp - 1] |= stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case XOR:
                    sp--; stack[sp - 1] ^= stack[sp];
                    if (!T(stack[sp - 1], rk)) csp = sp;
                    rk = step(rk, p, 0L, G, M1, M2); break;
                case SHL: sp--; stack[sp - 1] <<= stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case SHR: sp--; stack[sp - 1] >>= stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case USHR: sp--; stack[sp - 1] >>>= stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;

                case EQ: sp--; stack[sp - 1] = stack[sp - 1] == stack[sp] ? 1 : 0; rk = step(rk, p, 0L, G, M1, M2); break;
                case LT: sp--; stack[sp - 1] = stack[sp - 1] < stack[sp] ? 1 : 0; rk = step(rk, p, 0L, G, M1, M2); break;
                case GT: sp--; stack[sp - 1] = stack[sp - 1] > stack[sp] ? 1 : 0; rk = step(rk, p, 0L, G, M1, M2); break;

                case JMP:
                    v = X(i4(code, pc), (int) (rk >>> 32));
                    pc = v; rk = at(seed, v, G, M1, M2); break;
                case JZ:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    if (stack[--sp] == 0) { pc = v; rk = at(seed, v, G, M1, M2); }
                    else rk = step(rk, p, v, G, M1, M2);
                    break;
                case JNZ:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    if (stack[--sp] != 0) { pc = v; rk = at(seed, v, G, M1, M2); }
                    else rk = step(rk, p, v, G, M1, M2);
                    break;
                // CALL target: arguments are already on the stack, at fp-1, fp-2, ...
                case CALL:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    retPcs = frames(retPcs, oneMore(csp));
                    savedFps = frames(savedFps, oneMore(csp));
                    savedKeys = frames(savedKeys, oneMore(csp));
                    retPcs[csp] = pc;
                    savedFps[csp] = fp;
                    savedKeys[csp] = step(rk, p, v, G, M1, M2);
                    csp++;
                    fp = sp;
                    pc = v;
                    rk = at(seed, v, G, M1, M2);
                    break;
                // RET n: pop the result, drop the frame and n arguments, push the result.
                case RET:
                    v = X(i4(code, pc), (int) (rk >>> 32));
                    w = stack[--sp];
                    if (csp == 0) {
                        if (v != args.length) throw new IllegalStateException();
                        return w;
                    }
                    sp = fp - v;
                    stack[sp++] = w;
                    csp--;
                    pc = retPcs[csp];
                    fp = savedFps[csp];
                    rk = savedKeys[csp];
                    break;
                case ENTER:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    int locals = v & 0xFFFF, reserve = v >>> 16;
                    long needed = (long) fp + locals + reserve;
                    if (needed > Integer.MAX_VALUE - 8L) throw new IllegalStateException("VM stack overflow");
                    stack = values(stack, (int) needed);
                    sp = fp + locals; rk = step(rk, p, v, G, M1, M2); break;
                case SEXT:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[sp - 1 - v] = (int) stack[sp - 1 - v]; rk = step(rk, p, v, G, M1, M2); break;
                case ISHL: sp--; stack[sp - 1] = (int) stack[sp - 1] << (int) stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case ISHR: sp--; stack[sp - 1] = (int) stack[sp - 1] >> (int) stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case IUSHR: sp--; stack[sp - 1] = (int) stack[sp - 1] >>> (int) stack[sp]; rk = step(rk, p, 0L, G, M1, M2); break;
                case HALT: return sp > 0 ? stack[sp - 1] : 0;

                // Decoy shapes. They decode and update the key like real handlers.
                case DECOY0:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    sp -= v & 3; stack[sp - 1] ^= rk * v;
                    rk = step(rk, p, v, G, M1, M2); break;
                case DECOY0 + 1:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    fp += v;
                    if (!T(stack[sp - 1], rk)) sp = 0;
                    stack[sp++] = XL(rk, v);
                    rk = step(rk, p, v, G, M1, M2); break;
                case DECOY0 + 2:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    if (stack[sp - 1] != 0) { pc = v; rk = at(seed, v, G, M1, M2); }
                    else rk = step(rk, p, v, G, M1, M2);
                    break;
                case DECOY0 + 3:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    savedKeys[csp] = rk; retPcs[csp] = v; csp++;
                    fp = sp - (v & 7);
                    rk = step(rk, p, v, G, M1, M2); break;
                case DECOY0 + 4:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[sp - 2] = stack[sp - 2] * v + stack[sp - 1]; sp--;
                    rk = step(rk, p, stack[sp], G, M1, M2); break;
                case DECOY0 + 5:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[fp + (v & 15)] = XL(stack[sp - 1], rk); sp -= 1 + (v >>> 29);
                    rk = step(rk, p, v, G, M1, M2); break;
                case DECOY0 + 6:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[sp - 1] = (stack[sp - 1] << (v & 31)) ^ (stack[sp - 1] >>> (v & 7));
                    rk = XL(rk, stack[sp - 1]) + v; break;
                case DECOY0 + 7:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    w = rk;
                    for (int i = 0; i < 3; i++) w = (w << 7 | w >>> 57) + (w ^ v);
                    stack[sp++] = w; pc -= v & 3;
                    rk = step(rk, p, w, G, M1, M2); break;
                case DECOY0 + 8:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[sp - 1] = cI((int) stack[sp - 1] + v);
                    rk = step(rk, p, stack[sp - 1], G, M1, M2); break;
                case DECOY0 + 9:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    sp--; stack[sp - 1] = cII((int) stack[sp - 1], (int) stack[sp] ^ v);
                    rk = step(rk, p, v, G, M1, M2); break;
                case DECOY0 + 10:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    stack[sp++] = cJ(stack[sp - 1] ^ rk);
                    rk = step(rk, p, v, G, M1, M2); break;
                case DECOY0 + 11:
                    v = X(i4(code, pc), (int) (rk >>> 32)); pc += 4;
                    sp--; stack[sp - 1] = cJJ(stack[sp - 1], stack[sp] + v);
                    rk = step(rk, p, v, G, M1, M2); break;

                default:
                    throw new IllegalStateException();
            }
        }
    }
}
