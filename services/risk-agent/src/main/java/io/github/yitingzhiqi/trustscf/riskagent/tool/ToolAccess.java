package io.github.yitingzhiqi.trustscf.riskagent.tool;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares the {@link AccessLevel} of a {@code @Tool} method. Every tool method of a {@link RiskTool} bean
 * must carry it: a tool without a declared level does not start (ADR-0008).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ToolAccess {

    AccessLevel value();
}
