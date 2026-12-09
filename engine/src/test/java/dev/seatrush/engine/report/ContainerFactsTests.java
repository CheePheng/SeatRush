package dev.seatrush.engine.report;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the engine report says about the container (Step 2, M9), read from copies of the files a container has: the
 * entrypoint's checks as given, the cgroup's peak memory and CPU time, and the system's memory; nulls where a file is
 * missing, as on a development machine.
 */
class ContainerFactsTests {

	@Test
	void readsTheCgroupAndTheSystemMemory(@TempDir Path root) throws IOException {
		write(root, "sys/fs/cgroup/memory.peak", "209715200\n");
		write(root, "sys/fs/cgroup/cpu.stat", "usage_usec 12345678\nuser_usec 10000000\nsystem_usec 2345678\n");
		write(root, "proc/meminfo", "MemTotal:        1015808 kB\nMemFree:          100000 kB\nMemAvailable:     524288 kB\n");
		String checks = "pid1=tini postgresUser=postgres devShmKiB=65536 dynamicSharedMemoryType=mmap synchronousCommit=off";
		assertThat(ContainerFacts.read(checks, root))
			.isEqualTo(new ContainerFacts(checks, 200L, 12.345678, 992L, 512L));
	}

	@Test
	void givesNullsWhereTheFilesAreMissing(@TempDir Path root) throws IOException {
		assertThat(ContainerFacts.read(null, root)).isEqualTo(new ContainerFacts(null, null, null, null, null));
		write(root, "sys/fs/cgroup/memory.peak", "not a number\n");
		write(root, "sys/fs/cgroup/cpu.stat", "user_usec 10\n");
		assertThat(ContainerFacts.read(null, root)).isEqualTo(new ContainerFacts(null, null, null, null, null));
	}

	private static void write(Path root, String file, String text) throws IOException {
		Path path = root.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, text);
	}

}
