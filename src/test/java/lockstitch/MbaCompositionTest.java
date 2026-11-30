package lockstitch;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;
import lockstitch.fixtures.FlowMix;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

class MbaCompositionTest {
    private static Map<String, byte[]> lower(Map<String, byte[]> in, int seed, boolean keyAfter) {
        var lowering = Lowering.transform(in);
        return keyAfter ? KeyThreading.transform(lowering.classes(), seed, lowering.lowered()) : lowering.classes();
    }

    private static final Map<String, UnaryOperator<Map<String, byte[]>>> PIPELINES = new LinkedHashMap<>();

    static {
        PIPELINES.put("mba", m -> Mba.transform(m, 5));
        PIPELINES.put("keys,mba", m -> Mba.transform(KeyThreading.transform(m, 5), 6));
        PIPELINES.put("mba,keys", m -> KeyThreading.transform(Mba.transform(m, 5), 6));
        PIPELINES.put("mba,keys(mba)", m -> KeyThreading.transform(Mba.transform(m, 5), 6, java.util.Set.of(), true));
        PIPELINES.put("lower,keys", m -> lower(m, 5, true));
        PIPELINES.put("lower,keys,mba", m -> Mba.transform(lower(m, 5, true), 7));
        PIPELINES.put("lower,mba,keys", m -> KeyThreading.transform(Mba.transform(lower(m, 5, false), 7), 6));
        PIPELINES.put("keys,lower", m -> Lowering.transform(KeyThreading.transform(m, 5)).classes());
        PIPELINES.put("keys,lower,mba", m -> Mba.transform(Lowering.transform(KeyThreading.transform(m, 5)).classes(), 8));
        PIPELINES.put("mba,lower,keys", m -> lower(Mba.transform(m, 9), 5, true));
        PIPELINES.put("keys(mba),mba", m -> Mba.transform(KeyThreading.transform(m, 5, java.util.Set.of(), true), 3));
    }

    @Test
    void passesComposeInAnyOrder() throws Exception {
        for (Class<?> type : new Class<?>[]{VmMath.class, FlowMix.class}) {
            var input = Map.of(Type.getInternalName(type), BehaviorSupport.bytes(type));
            for (var pipeline : PIPELINES.entrySet()) {
                try {
                    BehaviorSupport.assertSameBehavior(type, BehaviorSupport.define(pipeline.getValue().apply(input), type));
                } catch (Throwable t) {
                    throw new AssertionError(type.getSimpleName() + " via " + pipeline.getKey(), t);
                }
            }
        }
    }
}
