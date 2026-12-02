package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TransformationPropertyTest {
    private static final long MAX_CORPUS_MILLIS = 90_000;
    private static final int MAX_TRANSFORMED_BYTES = 4_000_000;

    private record Transformation(Map<String, byte[]> classes, Set<String> lowered) {}
    private record Pipeline(String name, EnumSet<Pass> passes) {}

    private static final Pipeline[] PIPELINES = {
            new Pipeline("bitserial", EnumSet.of(Pass.BITSERIAL)),
            new Pipeline("vm", EnumSet.of(Pass.VM)),
            new Pipeline("scramble", EnumSet.of(Pass.SCRAMBLE)),
            new Pipeline("keys", EnumSet.of(Pass.KEYS)),
            new Pipeline("full", EnumSet.allOf(Pass.class))
    };

    @Test
    void generatedProgramsAreDeterministicCollisionSafeAndStructurallyComplete() {
        var names = new HashSet<String>();
        for (int seed : SeedCorpus.EDGE) {
            GeneratedProgram first = GeneratedProgram.create(seed);
            GeneratedProgram second = GeneratedProgram.create(seed);
            assertEquals(first.internalName(), second.internalName(), "program seed=" + seed);
            assertArrayEquals(first.bytes(), second.bytes(), "program seed=" + seed);
            assertTrue(names.add(first.internalName()), "class-name collision for program seed=" + seed);
            VerifierSupport.assertInputCoverage(first);
        }
    }

    @Test
    void generatedOutputsLoadAndMatchAcrossSinglePassesAndFullPipeline() throws Exception {
        VerifierSupport.assertVerifierEnabled();
        long start = System.nanoTime();
        for (int programIndex = 0; programIndex < SeedCorpus.EDGE.length; programIndex++) {
            GeneratedProgram program = GeneratedProgram.create(SeedCorpus.EDGE[programIndex]);
            int passSeed = SeedCorpus.passSeed(programIndex);
            for (Pipeline pipeline : PIPELINES) {
                Transformation result = transform(program, passSeed, pipeline.passes());
                byte[] main = result.classes().get(program.internalName());
                String where = "program seed=" + program.seed() + ", pass seed=" + passSeed
                        + ", pipeline=" + pipeline.name();
                assertNotNull(main, where + " lost generated class");
                assertFalse(Arrays.equals(program.bytes(), main), where + " was silently ineffective");
                int totalBytes = result.classes().values().stream().mapToInt(b -> b.length).sum();
                assertTrue(totalBytes <= MAX_TRANSFORMED_BYTES,
                        where + " exceeded output bound: " + totalBytes);
                VerifierSupport.assertUnsupportedShapesPreserved(program, main, pipeline.name());
                if (pipeline.passes().contains(Pass.VM)) {
                    VerifierSupport.assertLoweringCoverage(program, result.lowered(), pipeline.name());
                } else {
                    assertTrue(result.lowered().isEmpty(), where + " unexpectedly lowered methods");
                }
                VerifierSupport.assertSameBehavior(program, result.classes(), passSeed, pipeline.name());
            }
        }
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis < MAX_CORPUS_MILLIS,
                "bounded generated corpus took " + elapsedMillis + " ms");
    }

    @Test
    void fullPipelineOutputIsDeterministicForProgramAndPassSeed() {
        GeneratedProgram program = GeneratedProgram.create(SeedCorpus.EDGE[0]);
        int passSeed = SeedCorpus.passSeed(0);
        Map<String, byte[]> first = transform(program, passSeed, EnumSet.allOf(Pass.class)).classes();
        Map<String, byte[]> second = transform(program, passSeed, EnumSet.allOf(Pass.class)).classes();
        assertEquals(first.keySet(), second.keySet());
        first.forEach((name, bytes) -> assertArrayEquals(bytes, second.get(name),
                "program seed=" + program.seed() + ", pass seed=" + passSeed + ", class=" + name));
    }

    private static Transformation transform(GeneratedProgram program, int passSeed, Set<Pass> passes) {
        var input = new LinkedHashMap<String, byte[]>();
        input.put(program.internalName(), program.bytes());
        var lowered = new HashSet<String>();
        var selection = Selection.of(input, passes, false);
        Map<String, byte[]> output = Lockstitch.protect(input, passSeed, lowered, selection, null);
        return new Transformation(output, Set.copyOf(lowered));
    }
}
