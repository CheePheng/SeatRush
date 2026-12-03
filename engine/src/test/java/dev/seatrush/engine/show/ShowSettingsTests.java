package dev.seatrush.engine.show;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import dev.seatrush.engine.bank.PretendBankSettings;
import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.seats.Hall;
import dev.seatrush.engine.seats.SeatSettings;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * {@code shared/show-settings.json} (ARCHITECTURE.md D32): the engine reads it, strictly, and its
 * numbers are the design's. The constants the earlier milestones used ({@code Hall.STANDARD},
 * {@code SeatSettings.STANDARD}, {@code PaymentSettings.STANDARD}, {@code PretendBankSettings.STANDARD})
 * now come from it.
 */
class ShowSettingsTests {

	@Test
	void theShippedFileHoldsTheDesignsNumbers() {
		ShowSettings settings = ShowSettings.standard();
		assertThat(settings.settingsVersion()).isEqualTo(1);
		assertThat(settings.hall().seats()).isEqualTo(432);
		assertThat(settings.hall()).isEqualTo(new ShowSettings.HallSize(18, 24));
		assertThat(settings.priceCoins()).isEqualTo(48);
		assertThat(settings.queue())
			.isEqualTo(new ShowSettings.Queue(3_000, 12, 40, 10_000, 2_000, ShowClock.FAST_FORWARD_SPEED));
		assertThat(settings.timers()).isEqualTo(new ShowSettings.Timers(120_000, 120_000, 10, 30_000, 180_000, 1_000));
		assertThat(settings.bots())
			.isEqualTo(new ShowSettings.Bots(3_000, 360, 60_000, 1_000, 4_000, 3, 8, 1_000, 3_000, 1_000, 180_000));
		assertThat(settings.payments())
			.isEqualTo(new ShowSettings.Payments(1_000, 4_000, 20_000, 30_000, 30_000, 2_000, 20, 15_000));
		assertThat(settings.bank()).isEqualTo(new ShowSettings.Bank(6_000, 2_000, 10_000, 1_000, 3_000, 1_000, 250));
		assertThat(settings.limits()).isEqualTo(new ShowSettings.Limits(2, 60_000, 1_800_000));
	}

	@Test
	void theEarlierConstantsComeFromTheFile() {
		ShowSettings settings = ShowSettings.standard();
		assertThat(Hall.STANDARD).isEqualTo(new Hall(18, 24)).isEqualTo(Hall.from(settings));
		assertThat(SeatSettings.STANDARD).isEqualTo(new SeatSettings(120_000, 10, 1_000));
		assertThat(PaymentSettings.STANDARD.priceCoins()).isEqualTo(48);
		assertThat(PaymentSettings.STANDARD.readTimeout()).isEqualTo(Duration.ofSeconds(4));
		assertThat(PaymentSettings.STANDARD.claimFor()).isEqualTo(Duration.ofSeconds(15));
		assertThat(PretendBankSettings.STANDARD.lateAnswer()).isEqualTo(Duration.ofSeconds(6));
		assertThat(PretendBankSettings.STANDARD.deliverEvery()).isEqualTo(Duration.ofMillis(250));
	}

	/** The engine reads the copy the build put on its classpath; it is the repository's file. */
	@Test
	void theClasspathCopyIsTheRepositorysFile() throws IOException {
		Path shared = Path.of(System.getProperty("seatrush.main.resources", "src/main/resources"))
			.resolve("../../../../shared/show-settings.json")
			.normalize();
		assertThat(shared).isRegularFile();
		try (var in = ShowSettings.class.getClassLoader().getResourceAsStream(ShowSettings.RESOURCE)) {
			assertThat(in).isNotNull();
			assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8))
				.isEqualTo(Files.readString(shared, StandardCharsets.UTF_8));
		}
	}

	@Test
	void aFieldNothingReadsIsRefused() {
		String json = shipped().replace("\"priceCoins\": 48,", "\"priceCoins\": 48,\n  \"priceCoin\": 48,");
		assertThatIllegalArgumentException().isThrownBy(() -> ShowSettings.parse(json))
			.withMessageContaining("priceCoin");
	}

	@Test
	void aMissingFieldIsRefused() {
		String json = shipped().replace("\"choosingCap\": 40,", "");
		assertThatIllegalArgumentException().isThrownBy(() -> ShowSettings.parse(json))
			.withMessageContaining("queue.choosingCap is missing");
	}

	@Test
	void aNumberThatIsNotWholeIsRefused() {
		String json = shipped().replace("\"gateRatePerSec\": 12,", "\"gateRatePerSec\": 12.5,");
		assertThatIllegalArgumentException().isThrownBy(() -> ShowSettings.parse(json))
			.withMessageContaining("queue.gateRatePerSec is not a whole number");
	}

	/** The staged timeout only works if the bank answers after the engine stops waiting. */
	@Test
	void aLateAnswerBeforeTheReadTimeoutIsRefused() {
		String json = shipped().replace("\"lateAnswerMs\": 6000,", "\"lateAnswerMs\": 3000,");
		assertThatIllegalArgumentException().isThrownBy(() -> ShowSettings.parse(json))
			.withMessageContaining("late answer");
	}

	/** The shows table allows speeds 1 and 8 only. */
	@Test
	void anotherFastForwardSpeedIsRefused() {
		String json = shipped().replace("\"fastForwardSpeed\": 8", "\"fastForwardSpeed\": 4");
		assertThatIllegalArgumentException().isThrownBy(() -> ShowSettings.parse(json))
			.withMessageContaining("fast-forward speed");
	}

	static String shipped() {
		try (var in = ShowSettings.class.getClassLoader().getResourceAsStream(ShowSettings.RESOURCE)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
