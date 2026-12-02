package lockstitch;

import static lockstitch.StackVm.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Programs run in the template interpreter and in generated ones (permuted opcodes, seeded keys). */
class StackVmTest {
    private static final byte[] ADDS = VmCode.assemble(PUSH, 2, PUSH, 3, ADD, HALT);
    private static final byte[] BRANCH = VmCode.assemble(PUSH, 1, JZ, "else", PUSH, 7, HALT, "else:", PUSH, 9, HALT);
    private static final byte[] BRANCH_TAKEN = VmCode.assemble(PUSH, 0, JZ, "else", PUSH, 7, HALT, "else:", PUSH, 9, HALT);
    private static final byte[] LOCALS = VmCode.assemble(
            PUSH, 5, CALL, "f", HALT,
            "f:", ENTER, 2, LOAD, -1, PUSH, 1, ADD, STORE, 0, LOAD, 0, PUSH, 2, MUL, STORE, 1, LOAD, 1, RET, 1);
    private static final byte[] WIDE = VmCode.assemble(PUSHL, 0x123456789ABCDEFL, PUSHL, -5L, ADD, HALT);

    /** fact(n): the argument is pushed by the caller; the entry takes it as args[0]. */
    private static final byte[] FACT = VmCode.assemble(
            "fact:", LOAD, -1, PUSH, 2, LT, JZ, "rec", PUSH, 1, RET, 1,
            "rec:", LOAD, -1, LOAD, -1, PUSH, 1, SUB, CALL, "fact", MUL, RET, 1);
    private static final byte[] DEEP = VmCode.assemble(
            "count:", ENTER, 2 << 16, LOAD, -1, PUSH, 0, EQ, JZ, "again", PUSH, 7, RET, 1,
            "again:", LOAD, -1, PUSH, 1, SUB, CALL, "count", RET, 1);
    private static final byte[] LARGE_FRAME = VmCode.assemble(
            ENTER, (2 << 16) | 9_000, LOAD, -1, STORE, 8_999, LOAD, 8_999, RET, 1);

    private static long run(byte[] plain, int seed, boolean generated, long... args) throws Exception {
        var params = generated ? VmRuntime.params(new Random(seed)) : VmRuntime.TEMPLATE;
        byte[] runtime = generated ? VmRuntime.generate(params, List.of(), new Random(seed)) : null;
        long streamSeed = seed * 0x9E3779B97F4A7C15L;
        return VmCode.exec(VmCode.encrypt(plain, params, streamSeed), params, runtime, streamSeed, args);
    }

    @Test
    void runsPrograms() throws Exception {
        for (int seed = 0; seed < 4; seed++) {
            for (boolean generated : new boolean[]{false, true}) {
                assertEquals(5, run(ADDS, seed, generated));
                assertEquals(7, run(BRANCH, seed, generated));
                assertEquals(9, run(BRANCH_TAKEN, seed, generated));
                assertEquals(12, run(LOCALS, seed, generated));
                assertEquals(0x123456789ABCDEFL - 5, run(WIDE, seed, generated));
                assertEquals(3_628_800, run(FACT, seed, generated, 10));
                assertEquals(1, run(FACT, seed, generated, 0));
            }
        }
    }


    @Test
    void growsValueAndCallFrameStorage() throws Exception {
        for (boolean generated : new boolean[]{false, true}) {
            assertEquals(7, run(DEEP, 19, generated, 3_000));
            assertEquals(0x12345678L, run(LARGE_FRAME, 19, generated, 0x12345678L));
        }
    }

    @Test
    void generatedInterpretersDifferPerBuild() {
        var a = VmRuntime.params(new Random(1));
        var b = VmRuntime.params(new Random(2));
        assertNotEquals(a.name(), b.name());
        assertFalse(java.util.Arrays.equals(a.perm(), b.perm()));
        assertFalse(java.util.Arrays.equals(VmRuntime.generate(a, List.of(), new Random(1)),
                VmRuntime.generate(b, List.of(), new Random(2))));
        assertArrayEquals(VmRuntime.generate(a, List.of(), new Random(1)),
                VmRuntime.generate(a, List.of(), new Random(1)));
    }

    /** A changed stream byte or seed must raise an error or change the result, never go unnoticed. */
    @Test
    void tamperingChangesTheOutcome() throws Exception {
        int seed = 3;
        var params = VmRuntime.params(new Random(seed));
        byte[] runtime = VmRuntime.generate(params, List.of(), new Random(seed));
        long streamSeed = 0x1234567L;
        byte[] code = VmCode.encrypt(FACT, params, streamSeed);
        for (int i = 0; i < code.length; i++) {
            byte[] bad = code.clone();
            bad[i] ^= 0x10;
            assertTrue(differs(code, bad, params, runtime, streamSeed, streamSeed), "byte " + i);
        }
        for (long other : new long[]{streamSeed + 1, streamSeed ^ (1L << 40), ~streamSeed}) {
            assertTrue(differs(code, code, params, runtime, streamSeed, other), "seed " + other);
        }
    }

    private static boolean differs(byte[] good, byte[] bad, VmRuntime.Params p, byte[] runtime, long encSeed,
            long runSeed) throws Exception {
        for (long n : new long[]{0, 1, 2, 5, 9}) {
            long expected = VmCode.exec(good, p, runtime, encSeed, n);
            try {
                if (VmCode.exec(bad, p, runtime, runSeed, n) != expected) return true;
            } catch (RuntimeException | Error e) {
                return true;
            }
        }
        return false;
    }
}
