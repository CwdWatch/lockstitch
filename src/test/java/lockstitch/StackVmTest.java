package lockstitch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Instruction operands are LEB128; PUSH/LOAD/STORE payloads are zigzag-encoded. */
class StackVmTest {
    private static long run(byte[] code) {
        return new StackVm(code, 1024, 256).run();
    }

    @Test
    void addsTwoValues() {
        byte[] code = {
            StackVm.PUSH, 4,   // 2
            StackVm.PUSH, 6,   // 3
            StackVm.ADD, 0,
            StackVm.HALT, 0,
        };
        assertEquals(5, run(code));
    }

    @Test
    void branchSkippedWhenConditionIsNonZero() {
        byte[] code = {
            StackVm.PUSH, 2,    // 1
            StackVm.JZ, 8,
            StackVm.PUSH, 14,   // 7
            StackVm.HALT, 0,
            StackVm.PUSH, 18,   // 9
            StackVm.HALT, 0,
        };
        assertEquals(7, run(code));
        code[1] = 0;            // push 0 takes the branch instead
        assertEquals(9, run(code));
    }

    @Test
    void recursiveCallsReturnThroughSavedFrames() {
        byte[] code = {
            StackVm.PUSH, 20,      // 0: 10
            StackVm.CALL, 6,       // 2
            StackVm.HALT, 0,       // 4
            // fact(n), argument at fp-1
            StackVm.LOAD, 1,       // 6
            StackVm.PUSH, 4,       // 8: 2
            StackVm.LT, 0,         // 10
            StackVm.JZ, 18,        // 12
            StackVm.PUSH, 2,       // 14: 1
            StackVm.RET, 1,        // 16
            StackVm.LOAD, 1,       // 18
            StackVm.LOAD, 1,       // 20
            StackVm.PUSH, 2,       // 22: 1
            StackVm.SUB, 0,        // 24
            StackVm.CALL, 6,       // 26
            StackVm.MUL, 0,        // 28
            StackVm.RET, 1,        // 30
        };
        assertEquals(3_628_800, run(code));
    }

    @Test
    void reservesLocalsAboveTheFramePointer() {
        // callee: local0 = arg + 1; local1 = local0 * 2; return local1
        byte[] code = {
            StackVm.PUSH, 10,      //  0: 5
            StackVm.CALL, 6,       //  2
            StackVm.HALT, 0,       //  4
            StackVm.ENTER, 4,      //  6: reserve fp+0, fp+1
            StackVm.LOAD, 1,       //  8: arg at fp-1
            StackVm.PUSH, 2,       // 10: 1
            StackVm.ADD, 0,        // 12
            StackVm.STORE, 0,      // 14: local0 = 6
            StackVm.LOAD, 0,       // 16
            StackVm.PUSH, 4,       // 18: 2
            StackVm.MUL, 0,        // 20
            StackVm.STORE, 1,      // 22: local1 = 12
            StackVm.LOAD, 1,       // 24
            StackVm.RET, 1,        // 26
        };
        assertEquals(12, run(code));
    }
}
