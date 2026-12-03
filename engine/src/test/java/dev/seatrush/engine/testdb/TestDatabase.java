package dev.seatrush.engine.testdb;

/**
 * A running PostgreSQL 18 for tests or local development: where to connect, and how to stop it.
 */
public interface TestDatabase extends AutoCloseable {

	/** Which kind this is: {@code zonky} or {@code testcontainers}. */
	String kind();

	String jdbcUrl();

	String username();

	String password();

	/** Stops the server and throws its data away. */
	@Override
	void close();

}
