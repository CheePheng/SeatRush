package dev.seatrush.engine.api;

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
 * The API tests' Spring context: the engine with its web server on random ports (the API, the
 * management server and Pretend Bank's loopback connector), the shipped payment timings (the staged
 * first payment times out after 4 s of real time), and the API's shows small (one row of 4 seats, no
 * bots) on a wall clock moved by hand ({@link ApiTestConfiguration}), so doors, turns, holds, the quiet
 * rule and the visitor's pause run at the tests' pace. The background jobs do not start on their own.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@WithTestDatabase
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "seatrush.pretend-bank.port=0")
@Import(ApiTestConfiguration.class)
public @interface ApiTest {

}
