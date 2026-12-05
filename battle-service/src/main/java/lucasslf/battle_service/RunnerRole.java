package lucasslf.battle_service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Bean exists only when this process runs battles (runner/all). */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ConditionalOnExpression(
        "'${battle.role:all}' == 'runner' or '${battle.role:all}' == 'all'")
public @interface RunnerRole {
}
