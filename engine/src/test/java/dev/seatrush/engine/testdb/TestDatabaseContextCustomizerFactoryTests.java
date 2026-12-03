package dev.seatrush.engine.testdb;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * Which Spring test classes get the run's database, and which are refused. The classes below are
 * fixtures only: they are never run.
 */
class TestDatabaseContextCustomizerFactoryTests {

	private final TestDatabaseContextCustomizerFactory factory = new TestDatabaseContextCustomizerFactory();

	@Test
	void springLoadsTheFactoryForEveryTestContext() {
		List<ContextCustomizerFactory> factories = SpringFactoriesLoader
			.forDefaultResourceLocation(getClass().getClassLoader())
			.load(ContextCustomizerFactory.class);
		assertThat(factories).hasAtLeastOneElementOfType(TestDatabaseContextCustomizerFactory.class);
	}

	@Test
	void refusesASpringBootTestWithoutTheAnnotation() {
		assertThatIllegalStateException()
			.isThrownBy(() -> this.factory.createContextCustomizer(WithoutTheAnnotation.class, List.of()))
			.withMessageContaining(WithoutTheAnnotation.class.getName())
			.withMessageContaining("@WithTestDatabase");
	}

	@Test
	void givesAnnotatedClassesAndTheClassesNestedInThemEqualCustomizers() {
		ContextCustomizer outer = this.factory.createContextCustomizer(Annotated.class, List.of());
		ContextCustomizer nested = this.factory.createContextCustomizer(Annotated.Inner.class, List.of());
		// Equal customizers keep one cached context for every test class with the same configuration.
		assertThat(outer).isNotNull().isEqualTo(nested).hasSameHashCodeAs(nested);
	}

	@Test
	void leavesOtherSpringTestsAlone() {
		assertThat(this.factory.createContextCustomizer(PlainSpringTest.class, List.of())).isNull();
	}

	@SpringBootTest
	static class WithoutTheAnnotation {

	}

	@WithTestDatabase
	@SpringBootTest
	static class Annotated {

		@Nested
		class Inner {

		}

	}

	@SpringJUnitConfig
	static class PlainSpringTest {

	}

}
