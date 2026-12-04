package dev.seatrush.engine.report;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.stream.Collectors;

import jdk.management.VirtualThreadSchedulerMXBean;
import org.jspecify.annotations.Nullable;

/**
 * What the JVM (or the native image) sees (Section 14's M9 row): processors, the virtual-thread
 * scheduler's parallelism, the maximum heap and the collectors. Logged once at start, and carried in
 * the engine report for the engineer view ("Java sees {1} processor and uses the {Serial} garbage
 * collector"). Where the management beans are missing, as they may be in a native image, it says what
 * it can.
 * @param parallelism the scheduler's, or the property as set when its bean is missing
 * @param collectors the collectors' names, or {@code unknown}
 */
public record RuntimeFacts(int processors, @Nullable String parallelism, long maxHeapMiB, String collectors) {

	/** The property that sets the virtual-thread scheduler's parallelism. */
	static final String PARALLELISM = "jdk.virtualThreadScheduler.parallelism";

	public static RuntimeFacts now() {
		String parallelism;
		String collectors;
		try {
			parallelism = String
				.valueOf(ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class).getParallelism());
			collectors = ManagementFactory.getGarbageCollectorMXBeans()
				.stream()
				.map(GarbageCollectorMXBean::getName)
				.collect(Collectors.joining(", "));
		}
		catch (RuntimeException | LinkageError ex) {
			parallelism = System.getProperty(PARALLELISM) + " (as set; the scheduler's bean is not available)";
			collectors = "unknown";
		}
		return new RuntimeFacts(Runtime.getRuntime().availableProcessors(), parallelism,
				Runtime.getRuntime().maxMemory() / (1024 * 1024), collectors);
	}

}
