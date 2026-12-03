package dev.seatrush.engine.show;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import dev.seatrush.engine.testdb.WithTestDatabase;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/**
 * The show tests' Spring context: the engine as it ships, on real time, with its web server on
 * random ports (the bots' and the visitor's payments reach Pretend Bank over loopback HTTP), the
 * real wall clock and the real bank client. As in every test context, the background jobs do not
 * start on their own; a test that runs a whole show starts them, as the engine does.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@WithTestDatabase
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "seatrush.pretend-bank.port=0")
public @interface ShowTest {

}
