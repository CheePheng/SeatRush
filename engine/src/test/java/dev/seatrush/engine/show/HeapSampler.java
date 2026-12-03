package dev.seatrush.engine.show;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.time.Duration;
import java.util.List;

/**
 * Samples the JVM's heap while a show runs, for the record of what a show costs on this machine
 * (TASKS.md M4): the most heap in use at any sample, every 20 ms, on a platform thread of its own,
 * and the collections in between. The heap in use includes garbage not yet collected, so the peak
 * depends on the collector and its heap size as well as on the show; both are printed with it.
 */
final class HeapSampler implements AutoCloseable {

	private static final Duration EVERY = Duration.ofMillis(20);

	private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();

	private final List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();

	private final long collectionsBefore;

	private final long collectionMsBefore;

	private final Thread thread;

	private volatile boolean stopped;

	private volatile long peakUsed;

	private volatile long peakCommitted;

	private volatile long samples;

	private HeapSampler() {
		this.collectionsBefore = this.collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
		this.collectionMsBefore = this.collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
		this.thread = Thread.ofPlatform().daemon().name("heap-sampler").unstarted(this::sample);
	}

	static HeapSampler start() {
		HeapSampler sampler = new HeapSampler();
		sampler.thread.start();
		return sampler;
	}

	private void sample() {
		while (!this.stopped) {
			MemoryUsage heap = this.memory.getHeapMemoryUsage();
			this.peakUsed = Math.max(this.peakUsed, heap.getUsed());
			this.peakCommitted = Math.max(this.peakCommitted, heap.getCommitted());
			this.samples++;
			try {
				Thread.sleep(EVERY);
			}
			catch (InterruptedException ex) {
				return;
			}
		}
	}

	@Override
	public void close() throws InterruptedException {
		this.stopped = true;
		this.thread.join();
	}

	/** One line: the peak heap in use, the heap committed and its maximum, the collector and its work. */
	String report() {
		long collections = this.collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum()
				- this.collectionsBefore;
		long collectionMs = this.collectors.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum()
				- this.collectionMsBefore;
		return String.format("peak heap used %d MiB (%d samples, every %d ms), peak committed %d MiB, max heap %d MiB, "
				+ "collectors %s, %d collections taking %d ms", mib(this.peakUsed), this.samples, EVERY.toMillis(),
				mib(this.peakCommitted), mib(this.memory.getHeapMemoryUsage().getMax()),
				this.collectors.stream().map(GarbageCollectorMXBean::getName).toList(), collections, collectionMs);
	}

	long peakUsedMiB() {
		return mib(this.peakUsed);
	}

	private static long mib(long bytes) {
		return bytes / (1024 * 1024);
	}

}
