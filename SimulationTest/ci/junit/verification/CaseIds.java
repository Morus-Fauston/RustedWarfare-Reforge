package verification;

import java.lang.annotation.*;

/** Stable first arguments for providers other than string ValueSource, or case: URIs of dynamic tests. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface CaseIds {
    String[] value();
}
