package dev.seatrush.engine.testdb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Where the embedded PostgreSQL lives, and the clean-up of servers left behind by killed JVMs that
 * runs before each start. No PostgreSQL is started here.
 */
class ZonkyDatabaseTests {

	private static final Path BUILD_DIRECTORY = Path.of(System.getProperty("seatrush.build.dir", "target"))
		.toAbsolutePath()
		.normalize();

	@Test
	void theServersLiveOutsideTheBuildDirectory() {
		// After a forced stop of the dev engine, mvn clean would delete the running server's lock and
		// pid files from target/ but not its folder; the next start could then neither find nor stop it.
		Path folder = ZonkyDatabase.directory();
		assertThat(folder.startsWith(BUILD_DIRECTORY)).as("%s is under %s", folder, BUILD_DIRECTORY).isFalse();
		// Raw: AssertJ's endsWith(Path) first resolves the folder on disk, and a fresh clone has none
		// until zonky first starts (never, in CI's run on Testcontainers; found by M7's first run).
		assertThat(folder).endsWithRaw(Path.of(".tools", "embedded-pg"));
	}

	/**
	 * The clean-up is best effort: whatever goes wrong in it is logged, and the start goes on. A
	 * folder that cannot be listed stands in for the errors met during a walk, such as another JVM
	 * deleting the same leftover at the same moment.
	 */
	@Test
	void anErrorInOneLeftoverNeitherFailsTheStartNorStopsTheCleanUp() throws IOException {
		Path folder = Files.createDirectories(BUILD_DIRECTORY.resolve("cleanup-tests").resolve(UUID.randomUUID().toString()));
		// Three leftovers of killed JVMs: zonky's lock file is there, and nobody holds it.
		Path broken = leftover(folder, "data-broken");
		Path unlistable = Files.createDirectories(broken.resolve("base"));
		Path running = leftover(folder, "data-running");
		Files.writeString(running.resolve("postmaster.pid"), "0\n");
		Path plain = leftover(folder, "data-plain");
		Runnable restore = denyListing(unlistable);
		try {
			assumeFalse(canList(unlistable), "this user can list any folder, so the error cannot be staged");

			assertThatCode(() -> ZonkyDatabase.stopOrphans(folder)).doesNotThrowAnyException();

			assertThat(plain).doesNotExist();
			assertThat(running).doesNotExist();
		}
		finally {
			restore.run();
			deleteTree(folder);
		}
	}

	private static Path leftover(Path folder, String name) throws IOException {
		Path data = Files.createDirectories(folder.resolve(name));
		Files.createFile(data.resolve("epg-lock"));
		return data;
	}

	/** Takes away this user's right to list the folder, and returns what gives it back. */
	private static Runnable denyListing(Path directory) throws IOException {
		AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
		if (acl != null) {
			List<AclEntry> original = acl.getAcl();
			List<AclEntry> denied = new ArrayList<>();
			// Deny entries come first in a Windows access list.
			denied.add(AclEntry.newBuilder()
				.setType(AclEntryType.DENY)
				.setPrincipal(Files.getOwner(directory))
				.setPermissions(AclEntryPermission.LIST_DIRECTORY)
				.build());
			denied.addAll(original);
			acl.setAcl(denied);
			return () -> unchecked(() -> acl.setAcl(original));
		}
		Set<PosixFilePermission> original = Files.getPosixFilePermissions(directory);
		Files.setPosixFilePermissions(directory, EnumSet.noneOf(PosixFilePermission.class));
		return () -> unchecked(() -> Files.setPosixFilePermissions(directory, original));
	}

	private static boolean canList(Path directory) throws IOException {
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
			return true;
		}
		catch (AccessDeniedException ex) {
			return false;
		}
	}

	private static void deleteTree(Path folder) throws IOException {
		if (!Files.exists(folder)) {
			return;
		}
		try (Stream<Path> paths = Files.walk(folder)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(path);
			}
		}
	}

	private static void unchecked(IoAction action) {
		try {
			action.run();
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	@FunctionalInterface
	private interface IoAction {

		void run() throws IOException;

	}

}
