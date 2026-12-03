package dev.seatrush.engine.testdb;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * PostgreSQL 18 in Docker through Testcontainers, the database of the CI runs
 * ({@code -Dseatrush.test.db=testcontainers}). It needs Docker, so it is never used on a machine
 * without it; zonky is the default there.
 */
final class TestcontainersDatabase implements TestDatabase {

	static final String IMAGE = "postgres:18";

	private final PostgreSQLContainer container;

	private TestcontainersDatabase(PostgreSQLContainer container) {
		this.container = container;
	}

	static TestcontainersDatabase start() {
		PostgreSQLContainer container = new PostgreSQLContainer(DockerImageName.parse(IMAGE));
		container.start();
		return new TestcontainersDatabase(container);
	}

	@Override
	public String kind() {
		return "testcontainers";
	}

	@Override
	public String jdbcUrl() {
		return this.container.getJdbcUrl();
	}

	@Override
	public String username() {
		return this.container.getUsername();
	}

	@Override
	public String password() {
		return this.container.getPassword();
	}

	@Override
	public void close() {
		this.container.stop();
	}

}
