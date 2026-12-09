package dev.seatrush.engine.report;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.seatrush.engine.show.ShowService;

import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;

/**
 * The engine report, {@code GET /actuator/engine} on the management port (ARCHITECTURE.md Section 9,
 * D23, D37), which the Durable Object's alarm reads to decide when to stop the container, and whose
 * {@code stats} it copies for {@code GET /api/v1/engine/stats}:
 * {@code { apiVersion, runningShows, idleForMs, showRanSinceStart, shows: [{ showId, visitor,
 * runningForMs }], endedShows: [{ showId, visitor, ranForMs, endedForMs }], stats }}. {@code idleForMs}
 * is the time since the last show ended, or since the start if none has run, and 0 while one runs; a
 * duration, so the two clocks never need to agree. {@code visitor} is the show's salted visitor hash, for
 * the visitor's show time today (D25). {@code endedShows} (added after M6's review) lists the shows that
 * ended in the last 10 minutes, how long each ran and how long ago it ended, so the Durable Object ends
 * each visitor's show when it ended, not at the next report.
 *
 * <p>{@code stats}, since the engine started (M5): shows started and ended, buyers who joined a queue,
 * second tickets refused, seat requests and their 95th percentile in ms ({@link
 * dev.seatrush.engine.show.SeatRequestTimes}), and what the runtime sees ({@link RuntimeFacts}); since Step 2 (M9)
 * also what the container says about itself ({@link ContainerFacts}) and where the first API request came from
 * ({@link FirstApiRequest}), since nothing of the container's output can be read on Cloudflare.
 */
@Component
@Endpoint(id = "engine")
public class EngineReportEndpoint {

	/** The API version this engine speaks (Section 5, Versioning). */
	static final int API_VERSION = 1;

	private final ShowService shows;

	private final FirstApiRequest firstApiRequest;

	public EngineReportEndpoint(ShowService shows, FirstApiRequest firstApiRequest) {
		this.shows = shows;
		this.firstApiRequest = firstApiRequest;
	}

	@ReadOperation
	public Map<String, Object> report() {
		ShowService.Report report = this.shows.report();
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("apiVersion", API_VERSION);
		body.put("runningShows", report.runningShows());
		body.put("idleForMs", report.idleForMs());
		body.put("showRanSinceStart", report.showRanSinceStart());
		List<Map<String, Object>> running = new ArrayList<>();
		for (ShowService.RunningShow show : report.shows()) {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("showId", show.showId().toString());
			entry.put("visitor", show.visitor());
			entry.put("runningForMs", show.runningForMs());
			running.add(entry);
		}
		body.put("shows", running);
		List<Map<String, Object>> ends = new ArrayList<>();
		for (ShowService.ShowEnd end : report.endedShows()) {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("showId", end.showId().toString());
			entry.put("visitor", end.visitor());
			entry.put("ranForMs", end.ranForMs());
			entry.put("endedForMs", end.endedForMs());
			ends.add(entry);
		}
		body.put("endedShows", ends);
		ShowService.Stats counts = report.stats();
		RuntimeFacts runtime = RuntimeFacts.now();
		Map<String, Object> stats = new LinkedHashMap<>();
		stats.put("uptimeMs", counts.uptimeMs());
		stats.put("showsStarted", counts.showsStarted());
		stats.put("showsEnded", counts.showsEnded());
		stats.put("buyers", counts.buyers());
		stats.put("secondTicketsRefused", counts.secondTicketsRefused());
		stats.put("seatRequests", counts.seatRequests());
		stats.put("seatRequestP95Ms", counts.seatRequestP95Ms());
		Map<String, Object> facts = new LinkedHashMap<>();
		facts.put("processors", runtime.processors());
		facts.put("parallelism", runtime.parallelism());
		facts.put("maxHeapMiB", runtime.maxHeapMiB());
		facts.put("collectors", runtime.collectors());
		ContainerFacts container = ContainerFacts.now();
		Map<String, Object> containerFacts = new LinkedHashMap<>();
		containerFacts.put("checks", container.checks());
		containerFacts.put("memoryPeakMiB", container.memoryPeakMiB());
		containerFacts.put("cpuSeconds", container.cpuSeconds());
		containerFacts.put("memoryTotalMiB", container.memoryTotalMiB());
		containerFacts.put("memoryAvailableMiB", container.memoryAvailableMiB());
		facts.put("container", containerFacts);
		facts.put("firstApiRequestFrom", this.firstApiRequest.from());
		stats.put("runtime", facts);
		body.put("stats", stats);
		return body;
	}

}
