package dev.seatrush.engine.report;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RuntimeFacts}: a missing management bean costs only its own fact, as in the native image,
 * which has the collectors' beans but not the virtual-thread scheduler's (found in Step 2).
 */
class RuntimeFactsTests {

	@Test
	void aMissingSchedulerBeanLeavesTheCollectorsKnown() {
		RuntimeFacts facts = RuntimeFacts.read(() -> {
			throw new IllegalArgumentException("no VirtualThreadSchedulerMXBean");
		}, () -> "young generation scavenger, complete scavenger");
		assertThat(facts.parallelism()).endsWith(" (as set; the scheduler's bean is not available)");
		assertThat(facts.collectors()).isEqualTo("young generation scavenger, complete scavenger");
	}

	@Test
	void aMissingCollectorBeanLeavesTheParallelismKnown() {
		RuntimeFacts facts = RuntimeFacts.read(() -> "2", () -> {
			throw new NoClassDefFoundError("java/lang/management/GarbageCollectorMXBean");
		});
		assertThat(facts.parallelism()).isEqualTo("2");
		assertThat(facts.collectors()).isEqualTo("unknown");
		assertThat(RuntimeFacts.now().collectors()).isNotEqualTo("unknown");
	}

}
