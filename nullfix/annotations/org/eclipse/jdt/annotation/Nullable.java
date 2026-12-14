package org.eclipse.jdt.annotation;

import java.lang.annotation.*;

/** A minimal stand-in for the annotation of Eclipse. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ ElementType.TYPE_USE })
public @interface Nullable {
}
