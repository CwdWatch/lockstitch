package lockstitch;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Selects a method, or every method of a class, for protection. Without {@code --annotated-only} it can only
 * narrow the passes. The tool removes it from the output classes.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface Obfuscate {
    /** Pass names: bitserial, vm, scramble, keys. Empty means all passes. */
    String[] passes() default {};
}
