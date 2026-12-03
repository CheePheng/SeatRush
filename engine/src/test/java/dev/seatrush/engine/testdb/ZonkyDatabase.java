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
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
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
	 * The folder for the unpacked binaries and the data directories. Maven sets it to
	 * {@code engine/target/embedded-pg}, so nothing is written to the system temp folder.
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
		Path directory = Path.of(System.getProperty(DIRECTORY_PROPERTY, "target/embedded-pg")).toAbsolutePath();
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
	 * A JVM killed without running its shutdown hooks (a forced stop, or a closed console window
	 * on Windows) leaves its PostgreSQL running. Such a data directory still has zonky's lock file,
	 * but nobody holds the lock, so it can be stopped and deleted. zonky does the same, but only
	 * for directories more than 10 minutes old.
	 */
	private static void stopOrphans(Path directory) throws IOException {
		try (DirectoryStream<Path> dataDirectories = Files.newDirectoryStream(directory, "data-*")) {
			for (Path data : dataDirectories) {
				Path lockFile = data.resolve(ZONKY_LOCK_FILE);
				if (!Files.exists(lockFile) || !lockIsFree(lockFile)) {
					continue;
				}
				if (Files.exists(data.resolve("postmaster.pid"))) {
					logger.info("Stopping a PostgreSQL left behind in {}", data);
					stopServer(directory, data);
				}
				deleteRecursively(data);
			}
		}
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

	private static void stopServer(Path directory, Path data) {
		try (Stream<Path> candidates = Files.find(directory, 3, (path, attributes) -> {
			String name = path.getFileName().toString();
			return name.equals("pg_ctl") || name.equals("pg_ctl.exe");
		})) {
			Path pgCtl = candidates.findFirst().orElse(null);
			if (pgCtl == null) {
				logger.warn("No pg_ctl under {} to stop the server in {}", directory, data);
				return;
			}
			Process process = new ProcessBuilder(pgCtl.toString(), "-D", data.toString(), "-m", "fast", "-w", "stop")
				.redirectErrorStream(true)
				.redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.start();
			if (!process.waitFor(60, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				logger.warn("pg_ctl stop did not finish within 60 s for {}", data);
			}
		}
		catch (IOException ex) {
			logger.warn("Could not stop the server in {}", data, ex);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private static void deleteRecursively(Path data) {
		try (Stream<Path> paths = Files.walk(data)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		}
		catch (IOException ex) {
			logger.warn("Could not delete {}", data, ex);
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
