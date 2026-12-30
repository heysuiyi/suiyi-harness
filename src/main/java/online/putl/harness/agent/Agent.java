package online.putl.harness.agent;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Declares an identity. Only the host chooses its workspace and callable operations. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface Agent {
    /** Defaults to the kebab-case type name without a trailing Agent. */
    String value() default "";
}
