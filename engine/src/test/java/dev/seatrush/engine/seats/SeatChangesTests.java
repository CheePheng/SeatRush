package dev.seatrush.engine.seats;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SeatChangesTests {

	@Test
	void readersAskForTheChangesAfterTheLastCursorTheySaw() {
		SeatChanges changes = new SeatChanges();
		assertThat(changes.cursor()).isZero();
		assertThat(changes.since(0)).isEmpty();
		changes.add(100, 7, SeatState.HELD);
		changes.add(250, 7, SeatState.SOLD);
		changes.add(300, 9, SeatState.HELD);
		assertThat(changes.cursor()).isEqualTo(3);
		assertThat(changes.since(0)).containsExactly(new SeatChanges.Change(1, 100, 7, SeatState.HELD),
				new SeatChanges.Change(2, 250, 7, SeatState.SOLD), new SeatChanges.Change(3, 300, 9, SeatState.HELD));
		assertThat(changes.since(2)).containsExactly(new SeatChanges.Change(3, 300, 9, SeatState.HELD));
		assertThat(changes.since(3)).isEmpty();
		assertThat(changes.since(99)).isEmpty();
	}

	@Test
	void concurrentChangesGetOneCursorEach() throws Exception {
		SeatChanges changes = new SeatChanges();
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<?>> writers = new ArrayList<>();
			for (int writer = 0; writer < 50; writer++) {
				int seat = writer + 1;
				writers.add(executor.submit(() -> {
					for (int i = 0; i < 100; i++) {
						changes.add(i, seat, SeatState.HELD);
					}
				}));
			}
			for (Future<?> writer : writers) {
				writer.get();
			}
		}
		List<SeatChanges.Change> all = changes.since(0);
		assertThat(all).hasSize(5_000);
		for (int i = 0; i < all.size(); i++) {
			assertThat(all.get(i).cursor()).isEqualTo(i + 1);
		}
	}

}
