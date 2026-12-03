package dev.seatrush.engine.payments;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import dev.seatrush.engine.testdb.WithTestDatabase;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;

/**
 * The payment tests' one Spring context: the engine with its web server on random ports (the API,
 * the management server and Pretend Bank's loopback connector), the shipped payment timings (connect
 * 1 s, read 4 s, the staged answer after 6 s), a wall clock moved by hand, and the bank client with
 * faults ({@link FaultyBank}). The background jobs do not start on their own; tests run them.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@WithTestDatabase
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "seatrush.pretend-bank.port=0")
@Import(PaymentTestConfiguration.class)
public @interface PaymentTest {

}
