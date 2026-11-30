package lockstitch;

import java.nio.charset.StandardCharsets;

public final class StackVm {
    // Every instruction is: opcode byte, then one LEB128 varint operand.
    // Instructions that need no operand still carry one (encode it as 0),
    // so decoding is uniform.
    public static final int NOP = 0, PUSH = 1, POP = 2, DUP = 3, LOAD = 4, STORE = 5,
            ADD = 6, SUB = 7, MUL = 8, AND = 9, OR = 10, XOR = 11,
            SHL = 12, SHR = 13, USHR = 14, EQ = 15, LT = 16, GT = 17,
            JMP = 18, JZ = 19, JNZ = 20, CALL = 21, RET = 22, HALT = 23, ENTER = 24,
            // int semantics on long slots: an int value only guarantees its low 32 bits.
            // SEXT n sign-extends stack[sp-1-n]; the int shifts mask the count to 5 bits.
            SEXT = 25, ISHL = 26, ISHR = 27, IUSHR = 28;

    private final byte[] code;
    private final long[] stack;
    private final int[] retPcs;
    private final int[] savedFps;
    private int pc, sp, fp, csp;

    public StackVm(byte[] code, int stackSize, int maxCallDepth) {
        this.code = code;
        this.stack = new long[stackSize];
        this.retPcs = new int[maxCallDepth];
        this.savedFps = new int[maxCallDepth];
    }

    private long readVarint() {
        long result = 0;
        int shift = 0;
        while (true) {
            byte b = code[pc++];
            result |= (long) (b & 0x7F) << shift;
            if (b >= 0) return result;
            shift += 7;
            if (shift >= 64) throw new IllegalStateException("varint too long at " + (pc - 1));
        }
    }

    private long readSigned() {
        long v = readVarint();
        return (v >>> 1) ^ -(v & 1); // zigzag decode
    }

    /** Entry point for lowered method bodies. Arguments sit below the frame, as for CALL. */
    public static long exec(String code, int entry, long[] args) {
        var vm = new StackVm(code.getBytes(StandardCharsets.ISO_8859_1), 8192, 1024);
        System.arraycopy(args, 0, vm.stack, 0, args.length);
        return vm.run(entry, args.length);
    }

    public long run() {
        return run(0, 0);
    }

    private long run(int entry, int entryArgs) {
        pc = entry; sp = entryArgs; fp = entryArgs; csp = 0;
        while (true) {
            int op = code[pc++] & 0xFF;
            switch (op) {
                case NOP: readVarint(); break;
                case PUSH: stack[sp++] = readSigned(); break;
                case POP: readVarint(); sp--; break;
                case DUP: readVarint(); stack[sp] = stack[sp - 1]; sp++; break;
                case LOAD: stack[sp++] = stack[fp + (int) readSigned()]; break;
                case STORE: stack[fp + (int) readSigned()] = stack[--sp]; break;

                case ADD: readVarint(); sp--; stack[sp - 1] += stack[sp]; break;
                case SUB: readVarint(); sp--; stack[sp - 1] -= stack[sp]; break;
                case MUL: readVarint(); sp--; stack[sp - 1] *= stack[sp]; break;
                case AND: readVarint(); sp--; stack[sp - 1] &= stack[sp]; break;
                case OR:  readVarint(); sp--; stack[sp - 1] |= stack[sp]; break;
                case XOR: readVarint(); sp--; stack[sp - 1] ^= stack[sp]; break;
                case SHL:  readVarint(); sp--; stack[sp - 1] <<= stack[sp]; break;
                case SHR:  readVarint(); sp--; stack[sp - 1] >>= stack[sp]; break;
                case USHR: readVarint(); sp--; stack[sp - 1] >>>= stack[sp]; break;

                case EQ: readVarint(); sp--; stack[sp - 1] = stack[sp - 1] == stack[sp] ? 1 : 0; break;
                case LT: readVarint(); sp--; stack[sp - 1] = stack[sp - 1] <  stack[sp] ? 1 : 0; break;
                case GT: readVarint(); sp--; stack[sp - 1] = stack[sp - 1] >  stack[sp] ? 1 : 0; break;

                case JMP: pc = (int) readVarint(); break;
                case JZ: {
                    int target = (int) readVarint();
                    if (stack[--sp] == 0) pc = target;
                    break;
                }
                case JNZ: {
                    int target = (int) readVarint();
                    if (stack[--sp] != 0) pc = target;
                    break;
                }

                // CALL target: arguments are already on the stack, at fp-1, fp-2, ...
                case CALL: {
                    int target = (int) readVarint();
                    retPcs[csp] = pc;
                    savedFps[csp] = fp;
                    csp++;
                    fp = sp;
                    pc = target;
                    break;
                }
                // RET n: pop the result, drop the frame and n arguments, push the result.
                case RET: {
                    int argCount = (int) readVarint();
                    long result = stack[--sp];
                    if (csp == 0) return result;
                    sp = fp - argCount;
                    stack[sp++] = result;
                    csp--;
                    pc = retPcs[csp];
                    fp = savedFps[csp];
                    break;
                }
                case ENTER: sp = fp + (int) readVarint(); break;
                case SEXT: { int i = sp - 1 - (int) readVarint(); stack[i] = (int) stack[i]; break; }
                case ISHL:  readVarint(); sp--; stack[sp - 1] = (int) stack[sp - 1] << (int) stack[sp]; break;
                case ISHR:  readVarint(); sp--; stack[sp - 1] = (int) stack[sp - 1] >> (int) stack[sp]; break;
                case IUSHR: readVarint(); sp--; stack[sp - 1] = (int) stack[sp - 1] >>> (int) stack[sp]; break;
                case HALT: readVarint(); return sp > 0 ? stack[sp - 1] : 0;

                default:
                    throw new IllegalStateException("bad opcode " + op + " at " + (pc - 1));
            }
        }
    }

    public static void main(String[] args) {
        // Recursive factorial(10). Every operand here fits in one byte,
        // so each instruction is 2 bytes and address = 2 * index.
        // PUSH/LOAD/STORE operands are zigzag-encoded: 1 -> 2, -1 -> 1, 2 -> 4.
        byte[] code = {
            PUSH, 20,       //  0: push 10
            CALL, 6,        //  2: call fact
            HALT, 0,        //  4
            // fact(n), n is at fp-1
            LOAD, 1,        //  6: push n
            PUSH, 4,        //  8: push 2
            LT, 0,          // 10: n < 2
            JZ, 18,         // 12: if not, recurse
            PUSH, 2,        // 14: push 1
            RET, 1,         // 16
            LOAD, 1,        // 18: push n
            LOAD, 1,        // 20: push n
            PUSH, 2,        // 22: push 1
            SUB, 0,         // 24: n - 1
            CALL, 6,        // 26: fact(n - 1)
            MUL, 0,         // 28: n * fact(n - 1)
            RET, 1,         // 30
        };
        System.out.println(new StackVm(code, 1024, 256).run()); // 3628800
    }
}
