package dev.seatrush.engine;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.stream.Collectors;

import jdk.management.VirtualThreadSchedulerMXBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

@SpringBootApplication
public class EngineApplication {

	/**
	 * The JVM property that sets how many carrier threads run the virtual threads (bots, sweepers,
	 * the shows' conductors, the background jobs).
	 */
	static final String PARALLELISM = "jdk.virtualThreadScheduler.parallelism";

	/**
	 * The parallelism the engine sets unless the JVM was started with its own (ARCHITECTURE.md
	 * Section 8): set explicitly, so that on a fractional CPU one carrier stuck in native code cannot
	 * stall the bots, the HTTP requests and the gate together. M8b tunes it.
	 */
	static final String DEFAULT_PARALLELISM = "2";

	private static final Logger logger = LoggerFactory.getLogger(EngineApplication.class);

	public static void main(String[] args) {
		setVirtualThreadParallelism();
		SpringApplication.run(EngineApplication.class, args);
	}

	/**
	 * Sets the virtual-thread scheduler's parallelism, unless it is set already. It must run before
	 * the first virtual thread starts: the JDK reads it once, when it makes the scheduler.
	 */
	static void setVirtualThreadParallelism() {
		if (System.getProperty(PARALLELISM) == null) {
			System.setProperty(PARALLELISM, DEFAULT_PARALLELISM);
		}
	}

	/**
	 * One line at start: what the JVM sees, for the engineer view and M9 (Section 14). It never stops
	 * the engine: where the management beans are missing (a native image may lack them), it logs what
	 * it can.
	 */
	@EventListener(ApplicationReadyEvent.class)
	void logRuntime() {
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
		logger.info("Runtime: {} processors, virtual-thread scheduler parallelism {}, max heap {} MiB, collectors {}",
				Runtime.getRuntime().availableProcessors(), parallelism, Runtime.getRuntime().maxMemory() / (1024 * 1024),
				collectors);
	}

}
