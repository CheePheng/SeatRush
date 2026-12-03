package dev.seatrush.engine.testdb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PostgreSQL 18 from zonky's embedded-postgres: the real PostgreSQL binaries, unpacked and run as
 * a local process, so no Docker is needed. Their version comes from the
 * {@code embedded-postgres-binaries-bom} in {@code engine/pom.xml}. Each start gets an empty data
 * directory on a free port, deleted again by {@link #close()}.
 */
public final class ZonkyDatabase implements TestDatabase {

	/**
	 * The folder for the unpacked binaries and the data directories. {@code engine/pom.xml} sets it
	 * to the repository's {@code .tools/embedded-pg} for the tests and the dev engine. It must not
	 * be under {@code target/}: after a forced stop of the dev engine, {@code mvn clean} would
	 * delete the running server's lock and pid files but not its folder, and the server could then
	 * be neither found nor stopped.
	 */
	public static final String DIRECTORY_PROPERTY = "seatrush.test.pg.dir";

	/** zonky's own working folder (default: a folder in the system temp folder). */
	private static final String ZONKY_DIRECTORY_PROPERTY = "ot.epg.working-dir";

	/** The file zonky keeps locked in a data directory for as long as its JVM uses it. */
	private static final String ZONKY_LOCK_FILE = "epg-lock";

	private static final Logger logger = LoggerFactory.getLogger(ZonkyDatabase.class);

	private final EmbeddedPostgres postgres;

	private ZonkyDatabase(EmbeddedPostgres postgres) {
		this.postgres = postgres;
	}

	/**
	 * Starts PostgreSQL, after stopping any server left behind by a JVM that was killed.
	 * @param stopAtJvmExit whether zonky should also stop it from a JVM shutdown hook, in case
	 * {@link #close()} is never called. Callers that order their own shutdown pass {@code false}.
	 */
	public static ZonkyDatabase start(boolean stopAtJvmExit) {
		Path directory = directory();
		try {
			Files.createDirectories(directory);
			System.setProperty(ZONKY_DIRECTORY_PROPERTY, directory.toString());
			stopOrphans(directory);
			EmbeddedPostgres postgres = EmbeddedPostgres.builder()
				.setOverrideWorkingDirectory(directory.toFile())
				// Without this, the data directory would go to the system temp folder.
				.setDataDirectory(directory.resolve("data-" + UUID.randomUUID()))
				.setCleanDataDirectory(true)
				.setRegisterShutdownHook(stopAtJvmExit)
				.start();
			return new ZonkyDatabase(postgres);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Could not start the embedded PostgreSQL in " + directory, ex);
		}
	}

	/**
	 * The folder from {@value #DIRECTORY_PROPERTY}. Without it (a run outside Maven), the
	 * {@code .tools/embedded-pg} folder of the repository that holds the working directory.
	 */
	static Path directory() {
		String configured = System.getProperty(DIRECTORY_PROPERTY, "");
		if (!configured.isBlank()) {
			return Path.of(configured).toAbsolutePath().normalize();
		}
		for (Path folder = Path.of("").toAbsolutePath(); folder != null; folder = folder.getParent()) {
			if (Files.isRegularFile(folder.resolve("mvnw")) && Files.isDirectory(folder.resolve(".mvn"))) {
				return folder.resolve(".tools").resolve("embedded-pg");
			}
		}
		throw new IllegalStateException("Set -D" + DIRECTORY_PROPERTY + "=<folder>: there is no repository root "
				+ "(mvnw and .mvn) above " + Path.of("").toAbsolutePath());
	}

	/**
	 * A JVM killed without running its shutdown hooks (a forced stop, or a closed console window
	 * on Windows) leaves its PostgreSQL running. Such a data directory still has zonky's lock file,
	 * but nobody holds the lock, so it can be stopped and deleted. zonky does the same, but only
	 * for directories more than 10 minutes old.
	 *
	 * <p>Best effort: whatever fails here (another JVM cleaning up the same leftover at the same
	 * moment, a file in use) is logged, the other leftovers are still handled, and the start goes on.
	 */
	static void stopOrphans(Path directory) {
		List<Path> dataDirectories;
		try (Stream<Path> entries = Files.list(directory)) {
			dataDirectories = entries.filter((path) -> path.getFileName().toString().startsWith("data-")).toList();
		}
		catch (IOException | RuntimeException ex) {
			logger.warn("Could not look for a PostgreSQL left behind in {}: {}", directory, ex.toString());
			return;
		}
		for (Path data : dataDirectories) {
			try {
				stopOrphan(directory, data);
			}
			catch (IOException | RuntimeException ex) {
				logger.warn("Could not clean up {}: {}", data, ex.toString());
			}
		}
	}

	private static void stopOrphan(Path directory, Path data) throws IOException {
		Path lockFile = data.resolve(ZONKY_LOCK_FILE);
		if (!Files.exists(lockFile) || !lockIsFree(lockFile)) {
			return;
		}
		if (Files.exists(data.resolve("postmaster.pid"))) {
			logger.info("Stopping a PostgreSQL left behind in {}", data);
			stopServer(directory, data);
		}
		deleteRecursively(data);
	}

	private static boolean lockIsFree(Path lockFile) {
		try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
				FileLock lock = channel.tryLock()) {
			return lock != null;
		}
		catch (OverlappingFileLockException | IOException ex) {
			return false;
		}
	}

	private static void stopServer(Path directory, Path data) throws IOException {
		Path pgCtl = findPgCtl(directory);
		if (pgCtl == null) {
			logger.warn("No pg_ctl under {} to stop the server in {}", directory, data);
			return;
		}
		Process process = new ProcessBuilder(pgCtl.toString(), "-D", data.toString(), "-m", "fast", "-w", "stop")
			.redirectErrorStream(true)
			.redirectOutput(ProcessBuilder.Redirect.DISCARD)
			.start();
		try {
			if (!process.waitFor(60, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				logger.warn("pg_ctl stop did not finish within 60 s for {}", data);
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	/** pg_ctl from binaries zonky has unpacked, in {@code PG-<digest>/bin}. */
	private static @Nullable Path findPgCtl(Path directory) throws IOException {
		try (DirectoryStream<Path> binaries = Files.newDirectoryStream(directory, "PG-*")) {
			for (Path binary : binaries) {
				for (String name : List.of("pg_ctl.exe", "pg_ctl")) {
					Path pgCtl = binary.resolve("bin").resolve(name);
					if (Files.isRegularFile(pgCtl)) {
						return pgCtl;
					}
				}
			}
		}
		return null;
	}

	private static void deleteRecursively(Path data) throws IOException {
		try (Stream<Path> paths = Files.walk(data)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		}
	}

	@Override
	public String kind() {
		return "zonky";
	}

	@Override
	public String jdbcUrl() {
		return "jdbc:postgresql://localhost:" + this.postgres.getPort() + "/postgres";
	}

	@Override
	public String username() {
		return "postgres";
	}

	@Override
	public String password() {
		// The embedded server trusts local connections.
		return "";
	}

	/** Stops the server and deletes its data directory. Calling it again does nothing. */
	@Override
	public void close() {
		try {
			this.postgres.close();
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Could not stop the embedded PostgreSQL", ex);
		}
	}

}
