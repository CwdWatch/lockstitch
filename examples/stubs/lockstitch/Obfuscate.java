package lockstitch;

import java.lang.annotation.*;

/** Compile-time stand-in, used only until src/main provides the real annotation. */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface Obfuscate {
    String[] passes() default {};
}
