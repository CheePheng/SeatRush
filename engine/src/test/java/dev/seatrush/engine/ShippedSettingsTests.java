package dev.seatrush.engine;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Properties;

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

	@Test
	void theManagementServerExposesOnlyHealthWithoutDetailsOrALinksPage() {
		assertThat(this.environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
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
	 * engine sets 2 unless the JVM has its own, and the tests' JVM gets the same from Surefire, so the
	 * shows and bots in the tests run on as many carrier threads as the engine's.
	 */
	@Test
	void virtualThreadsRunOnTwoCarrierThreads() {
		assertThat(EngineApplication.DEFAULT_PARALLELISM).isEqualTo("2");
		assertThat(System.getProperty(EngineApplication.PARALLELISM)).isEqualTo(EngineApplication.DEFAULT_PARALLELISM);
		assertThat(ManagementFactory.getPlatformMXBean(VirtualThreadSchedulerMXBean.class).getParallelism())
			.isEqualTo(2);
		// A parallelism the JVM was started with is kept.
		EngineApplication.setVirtualThreadParallelism();
		assertThat(System.getProperty(EngineApplication.PARALLELISM)).isEqualTo("2");
	}

}
