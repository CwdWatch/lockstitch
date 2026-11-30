package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.Random;
import lockstitch.fixtures.FlowMix;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

class MbaTest {
    private static long reference(Mba.Kind kind, long x, long y) {
        return switch (kind) {
            case ADD -> x + y;
            case SUB -> x - y;
            case XOR -> x ^ y;
            case AND -> x & y;
            case OR -> x | y;
        };
    }

    @Test
    void linearIdentitiesHoldForEveryInputOnSmallWidths() {
        int width = 5, mask = (1 << width) - 1;
        for (var kind : Mba.Kind.values()) {
            for (int vars = 2; vars <= 3; vars++) {
                for (int seed = 0; seed < 25; seed++) {
                    var e = Mba.linear(kind, vars, new Random(seed), 2, 6);
                    for (int x = 0; x <= mask; x++) {
                        for (int y = 0; y <= mask; y++) {
                            for (int z = 0; z <= (vars == 3 ? mask : 0); z++) {
                                assertEquals(reference(kind, x, y) & mask, e.eval(new long[]{x, y, z}) & mask,
                                        kind + " " + e + " at " + x + "," + y + "," + z);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void identitiesDifferBetweenSeedsAndHaveSeveralTerms() {
        var seen = new java.util.HashSet<String>();
        for (int seed = 0; seed < 20; seed++) seen.add(Mba.linear(Mba.Kind.XOR, 2, new Random(seed), 3, 6).toString());
        assertTrue(seen.size() > 10, "expected varied identities, got " + seen.size());
    }

    @Test
    void polynomialMapsAreBijectiveAndInvertible() {
        var rng = new Random(5);
        for (int i = 0; i < 50; i++) {
            var p = Mba.Perm.random(rng, i % 2 == 0);
            var low = new java.util.HashSet<Long>();
            for (long x = 0; x < 256; x++) low.add(p.eval(x) & 0xFF);
            assertEquals(256, low.size());
            long y = rng.nextLong();
            assertEquals(y, p.eval(p.inverse(y)));
        }
    }

    @Test
    void decoderYieldsValueOnlyForItsKey() {
        var rng = new Random(11);
        long[] values = {0, 1, -1, 5, 255, 70000, Integer.MIN_VALUE, Integer.MAX_VALUE, Long.MIN_VALUE, 1L << 40, rng.nextLong()};
        for (long value : values) {
            for (boolean light : new boolean[]{false, true}) {
                int key = rng.nextInt();
                var d = IntegralConstants.decoder(value, key, rng.nextBoolean(), rng, light).expr();
                long other = rng.nextLong();
                assertEquals(value, d.eval(new long[]{key, other}), "wide");
                assertEquals((int) value, (int) d.eval(new long[]{key, other}), "narrow");
                assertNotEquals((int) value, (int) d.eval(new long[]{key ^ 1, other}));
                assertNotEquals(value, d.eval(new long[]{key + 1000, other}));
            }
        }
    }

    @Test
    void arithmeticPassPreservesBehaviorAndVariesWithSeed() throws Exception {
        for (Class<?> type : new Class<?>[]{VmMath.class, FlowMix.class}) {
            String name = Type.getInternalName(type);
            var input = Map.of(name, BehaviorSupport.bytes(type));
            var first = Mba.transform(input, 1);
            assertArrayEquals(first.get(name), Mba.transform(input, 1).get(name));
            assertFalse(java.util.Arrays.equals(first.get(name), Mba.transform(input, 2).get(name)));
            BehaviorSupport.assertSameBehavior(type, BehaviorSupport.define(first, type));
            BehaviorSupport.assertSameBehavior(type, BehaviorSupport.define(Mba.transform(input, 99), type));
        }
    }
}
