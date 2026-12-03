package dev.seatrush.engine.testdb;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Runs the annotated test class against the run's PostgreSQL 18; see
 * {@link TestDatabaseExtension}. Use it with {@code @SpringBootTest}, in either order.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ExtendWith(TestDatabaseExtension.class)
public @interface WithTestDatabase {

}
