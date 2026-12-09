package dev.seatrush.engine.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.jspecify.annotations.Nullable;

/**
 * What the container says about itself (ARCHITECTURE.md Section 14; M9), carried in the engine report because
 * nothing of the container's output can be read on Cloudflare: the entrypoint's first-wake checks
 * ({@code SEATRUSH_CONTAINER_CHECKS}, from {@code engine/entrypoint.sh}: PID 1, PostgreSQL's user, the size of
 * {@code /dev/shm} and two PostgreSQL settings), the most memory and the CPU time the container's processes have
 * used together (its cgroup, v2), and the memory the system has. Best effort: each is null where its file or
 * variable is missing, as on a development machine.
 * @param checks the entrypoint's checks, as it wrote them
 * @param memoryPeakMiB {@code memory.peak}, in MiB
 * @param cpuSeconds {@code cpu.stat}'s {@code usage_usec}, in seconds
 * @param memoryTotalMiB {@code /proc/meminfo}'s {@code MemTotal}, in MiB
 * @param memoryAvailableMiB {@code /proc/meminfo}'s {@code MemAvailable}, in MiB, when the report was made
 */
public record ContainerFacts(@Nullable String checks, @Nullable Long memoryPeakMiB, @Nullable Double cpuSeconds,
		@Nullable Long memoryTotalMiB, @Nullable Long memoryAvailableMiB) {

	/** The variable the entrypoint puts its checks in. */
	static final String CHECKS = "SEATRUSH_CONTAINER_CHECKS";

	private static final long MIB = 1024 * 1024;

	public static ContainerFacts now() {
		return read(System.getenv(CHECKS), Path.of("/"));
	}

	/** The facts as read below {@code root}: {@code /} in the container, a folder of copies in the tests. */
	static ContainerFacts read(@Nullable String checks, Path root) {
		Long peak = number(lines(root.resolve("sys/fs/cgroup/memory.peak")), "");
		Long usage = number(lines(root.resolve("sys/fs/cgroup/cpu.stat")), "usage_usec ");
		List<String> meminfo = lines(root.resolve("proc/meminfo"));
		Long total = number(meminfo, "MemTotal:");
		Long available = number(meminfo, "MemAvailable:");
		return new ContainerFacts(checks, (peak != null) ? peak / MIB : null,
				(usage != null) ? usage / 1_000_000.0 : null, (total != null) ? total / 1024 : null,
				(available != null) ? available / 1024 : null);
	}

	/** The number after {@code key} on the first line that starts with it; with {@code ""}, the first line's. */
	private static @Nullable Long number(List<String> lines, String key) {
		for (String line : lines) {
			if (line.startsWith(key)) {
				String[] words = line.substring(key.length()).trim().split("\\s+");
				try {
					return Long.parseLong(words[0]);
				}
				catch (NumberFormatException ex) {
					return null;
				}
			}
		}
		return null;
	}

	private static List<String> lines(Path file) {
		try {
			return Files.readAllLines(file, StandardCharsets.UTF_8);
		}
		catch (IOException | RuntimeException ex) {
			return List.of();
		}
	}

}
