package dev.seatrush.engine;

import java.lang.management.ManagementFactory;

import jdk.management.VirtualThreadSchedulerMXBean;

/**
 * Run by {@code ShippedSettingsTests} in a JVM of its own, started without Surefire's
 * {@code argLine}: the engine's first step in {@code main}, {@link EngineApplication#setVirtualThreadParallelism()},
 * before any virtual thread starts, then one virtual thread, then one line: the property as set, and
 * the parallelism of the scheduler the JDK made.
 */
public final class ParallelismProbe {

	private ParallelismProbe() {
	}

	public static void main(String[] args) throws InterruptedException {
		EngineApplication.setVirtualThreadParallelism();
		Thread.ofVirtual().start(() -> {
		}).join();
		System.out.println("parallelism " + System.getProperty(EngineApplication.PARALLELISM) + " "
				+ ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class).getParallelism());
	}

}
