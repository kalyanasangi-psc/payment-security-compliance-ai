package com.psc.core.shared.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares the authorization action of a controller method. The value must equal the operation's
 * {@code x-authz.action} in {@code openapi-core.yaml} (checked by contract tests). A controller
 * method without this annotation is denied at runtime and fails an ArchUnit rule.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Authz {
  String value();
}
