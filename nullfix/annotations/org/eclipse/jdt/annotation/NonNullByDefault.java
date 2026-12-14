package org.eclipse.jdt.annotation;

import java.lang.annotation.*;
import static org.eclipse.jdt.annotation.DefaultLocation.*;

/** A minimal stand-in for the annotation of Eclipse. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ ElementType.PACKAGE, ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.FIELD, ElementType.LOCAL_VARIABLE })
public @interface NonNullByDefault {
	DefaultLocation[] value() default { PARAMETER, RETURN_TYPE, FIELD, TYPE_BOUND, TYPE_ARGUMENT };
}
