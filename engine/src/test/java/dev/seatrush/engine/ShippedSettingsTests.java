package dev.seatrush.engine;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import dev.seatrush.engine.bank.PretendBankDatabase;
import dev.seatrush.engine.bank.PretendBankSettings;
import dev.seatrush.engine.payments.PaymentSettings;
import dev.seatrush.engine.testdb.TestDatabaseContextCustomizerFactory;
import dev.seatrush.engine.testdb.WithTestDatabase;
import dev.seatrush.engine.web.PretendBankConnector;
import jdk.management.VirtualThreadSchedulerMXBean;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ports and management settings the engine ships with (ARCHITECTURE.md D37), as Spring
 * resolves them, with no test overrides. {@link ManagementPortTests} checks the same settings over
 * HTTP, where the ports are random. From M3: Pretend Bank's port and pool, the payment timings, the
 * two migration locations, and the background jobs, which start with the engine.
 */
@WithTestDatabase
@SpringBootTest
class ShippedSettingsTests {

	@Autowired
	private Environment environment;

	@Autowired
	private PretendBankConnector bankConnector;

	@Autowired
	private PretendBankDatabase bankDatabase;

	@Autowired
	private PaymentSettings paymentSettings;

	@Autowired
	private PretendBankSettings bankSettings;

	@Test
	void theApiIsOn8080AndTheManagementServerOn8081() {
		assertThat(this.environment.getProperty("server.port", Integer.class)).isEqualTo(8080);
		assertThat(this.environment.getProperty("management.server.port", Integer.class)).isEqualTo(8081);
	}

	/** Health, and since M5 the engine report the Durable Object reads (Section 9). */
	@Test
	void theManagementServerExposesOnlyHealthAndTheEngineReportWithoutDetailsOrALinksPage() {
		assertThat(this.environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,engine");
		assertThat(this.environment.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
		assertThat(this.environment.getProperty("management.endpoints.web.discovery.enabled", Boolean.class))
			.isFalse();
	}

	@Test
	void pretendBankListensOnTheLoopbackAddressOnPort8090WithAPoolOfThree() {
		assertThat(this.environment.getProperty("seatrush.pretend-bank.port", Integer.class)).isEqualTo(8090);
		assertThat(this.bankConnector.configuredPort()).isEqualTo(8090);
		assertThat(PretendBankConnector.ADDRESS).isEqualTo("127.0.0.1");
		assertThat(this.bankDatabase.maximumPoolSize()).isEqualTo(3);
	}

	@Test
	void theBankCallTimesOutAfterFourSecondsAndTheStagedAnswerComesAfterSix() {
		assertThat(this.paymentSettings.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
		assertThat(this.paymentSettings.readTimeout()).isEqualTo(Duration.ofSeconds(4));
		assertThat(this.bankSettings.lateAnswer()).isEqualTo(Duration.ofSeconds(6));
		assertThat(this.bankSettings.lateAnswer()).isGreaterThan(this.paymentSettings.readTimeout());
		assertThat(this.bankSettings.firstCallback()).isEqualTo(Duration.ofSeconds(2));
		assertThat(this.bankSettings.firstCallbackAfterLate()).isEqualTo(Duration.ofSeconds(10));
		assertThat(this.paymentSettings.priceCoins()).isEqualTo(48);
	}

	@Test
	void flywayRunsTheEnginesAndTheBanksMigrations() {
		assertThat(this.environment.getProperty("spring.flyway.locations"))
			.isEqualTo("classpath:db/migration,classpath:db/bank");
	}

	/** The jobs start with the engine; the test contexts turn them off (one database for all). */
	@Test
	void theBackgroundJobsStartWithTheEngine() throws IOException {
		Properties shipped = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
		assertThat(shipped.getProperty(TestDatabaseContextCustomizerFactory.JOBS_AUTO_STARTUP)).isEqualTo("true");
		assertThat(this.environment.getProperty(TestDatabaseContextCustomizerFactory.JOBS_AUTO_STARTUP))
			.isEqualTo("false");
	}

	/**
	 * The virtual-thread scheduler's parallelism is set explicitly (ARCHITECTURE.md Section 8): the
	 * tests' JVM gets 2 from Surefire's {@code argLine}, the engine's own value, so the shows and bots
	 * in the tests run on as many carrier threads as the engine's.
	 */
	@Test
	void theTestsVirtualThreadsRunOnTwoCarrierThreads() {
		assertThat(EngineApplication.DEFAULT_PARALLELISM).isEqualTo("2");
		assertThat(System.getProperty(EngineApplication.PARALLELISM)).isEqualTo(EngineApplication.DEFAULT_PARALLELISM);
		assertThat(ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class).getParallelism())
			.isEqualTo(2);
	}

	/**
	 * The engine's own start, in JVMs of their own, started without Surefire's {@code argLine} and with
	 * 4 processors (so the JDK's default would be 4): {@code main}'s first step, run before any virtual
	 * thread, gives 2 carrier threads in a JVM started without a parallelism, and keeps the one a JVM
	 * was started with (3 here). Changed after M4's review: the test ran only in the tests' JVM, which
	 * Surefire starts with 2, the engine's own value, so a method that set 2 whatever the JVM had, or
	 * set nothing, passed it.
	 */
	@Test
	void theEngineRunsOnTwoCarrierThreadsUnlessTheJvmHasItsOwn() throws IOException, InterruptedException {
		assertThat(parallelismInAJvmOfItsOwn()).isEqualTo("parallelism 2 2");
		assertThat(parallelismInAJvmOfItsOwn("-D" + EngineApplication.PARALLELISM + "=3")).isEqualTo("parallelism 3 3");
	}

	/** Runs {@link ParallelismProbe} in a new JVM with 4 processors, and returns the line it prints. */
	private static String parallelismInAJvmOfItsOwn(String... options) throws IOException, InterruptedException {
		List<String> command = new ArrayList<>();
		command.add(ProcessHandle.current().info().command().orElseThrow());
		command.add("-XX:ActiveProcessorCount=4");
		command.addAll(List.of(options));
		command.addAll(List.of("-cp", System.getProperty("java.class.path"), ParallelismProbe.class.getName()));
		Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
		System.out.println("parallelism in a JVM of its own " + List.of(options) + ": " + output.strip());
		assertThat(process.exitValue()).as(output).isZero();
		return output.lines()
			.filter((line) -> line.startsWith("parallelism "))
			.reduce((first, last) -> last)
			.orElse(output);
	}

}
