package lockstitch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;

class AsmSmokeTest {
    @Test
    void readsCompiledClass() throws IOException {
        try (var input = AsmSmokeTest.class.getResourceAsStream("AsmSmokeTest.class")) {
            assertNotNull(input);
            var reader = new ClassReader(input);
            assertEquals(Type.getInternalName(AsmSmokeTest.class), reader.getClassName());
        }
    }
}
