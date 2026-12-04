package dev.seatrush.engine;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import dev.seatrush.engine.testdb.TestDatabase;
import dev.seatrush.engine.testdb.TestDatabaseExtension;
import dev.seatrush.engine.testdb.WithTestDatabase;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The packaged engine starts (Failsafe, after {@code package}; added after M5's review). M5 named the
 * dev app, which lives in {@code src/test}, as the main class of every goal of Spring Boot's Maven
 * plugin, so the jar's {@code Start-Class} was a class the jar does not contain: {@code java -jar}
 * stopped at once with {@code ClassNotFoundException}, and no test packaged and started the jar, so
 * {@code clean verify} stayed green. Here the jar's manifest must name {@link EngineApplication}, which
 * the jar must contain, and {@code java -jar} must start the engine against the test run's PostgreSQL,
 * on free ports, until the management port's health answers {@code UP}.
 */
@WithTestDatabase
class PackagedJarIT {

	/** How long the packaged engine may take to start: a few seconds here, more on a CI runner. */
	private static final Duration START = Duration.ofSeconds(120);

	@Test
	void theJarNamesTheEngineAsItsStartClassAndStarts() throws Exception {
		Path jar = Path.of(System.getProperty("seatrush.jar"));
		try (JarFile file = new JarFile(jar.toFile())) {
			Attributes manifest = file.getManifest().getMainAttributes();
			String startClass = manifest.getValue("Start-Class");
			System.out.println("packaged jar: " + jar.getFileName() + ", Start-Class " + startClass);
			assertThat(startClass).isEqualTo(EngineApplication.class.getName());
			assertThat(file.getEntry("BOOT-INF/classes/" + startClass.replace('.', '/') + ".class")).isNotNull();
			assertThat(file.stream().map(JarEntry::getName)).as("test classes in the jar")
				.noneMatch((name) -> name.contains("DevEngineApplication") || name.contains("ParallelismProbe"));
		}

		TestDatabase database = TestDatabaseExtension.database();
		int apiPort = freePort();
		int managementPort = freePort();
		int bankPort = freePort();
		Path log = Path.of(System.getProperty("seatrush.build.dir"), "packaged-jar-it.log");
		List<String> command = new ArrayList<>();
		command.add(ProcessHandle.current().info().command().orElseThrow());
		command.addAll(List.of("-jar", jar.toString(), "--server.port=" + apiPort,
				"--management.server.port=" + managementPort, "--seatrush.pretend-bank.port=" + bankPort,
				"--spring.datasource.url=" + database.jdbcUrl(), "--spring.datasource.username=" + database.username(),
				"--spring.datasource.password=" + database.password()));
		Process engine = new ProcessBuilder(command).redirectErrorStream(true)
			.redirectOutput(log.toFile())
			.start();
		try {
			String health = awaitHealth(engine, managementPort, log);
			String started = lines(log)
				.stream()
				.filter((line) -> line.contains("Started "))
				.findFirst()
				.orElse("");
			System.out.println("packaged jar: health " + health + "; " + started.strip());
			assertThat(health).contains("\"status\":\"UP\"");
			assertThat(started).contains("Started EngineApplication in");
		}
		finally {
			engine.destroy();
			if (!engine.waitFor(15, TimeUnit.SECONDS)) {
				engine.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
			}
		}
	}

	/** Polls the management port's health until it answers {@code 200}; fails if the engine exits first. */
	private static String awaitHealth(Process engine, int managementPort, Path log) throws Exception {
		HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
		HttpRequest request = HttpRequest
			.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/health"))
			.timeout(Duration.ofSeconds(2))
			.GET()
			.build();
		long deadline = System.nanoTime() + START.toNanos();
		while (System.nanoTime() < deadline) {
			if (!engine.isAlive()) {
				throw new AssertionError("The packaged engine exited with " + engine.exitValue() + ":\n" + tail(log));
			}
			try {
				HttpResponse<String> answer = client.send(request, HttpResponse.BodyHandlers.ofString());
				if (answer.statusCode() == 200) {
					return answer.body();
				}
			}
			catch (IOException ex) {
				// Not listening yet.
			}
			Thread.sleep(250);
		}
		throw new AssertionError("The packaged engine's health never answered within " + START + ":\n" + tail(log));
	}

	/** The log's lines, read as Latin-1, which never fails on bytes the console's encoding wrote. */
	private static List<String> lines(Path log) throws IOException {
		return Files.readString(log, StandardCharsets.ISO_8859_1).lines().toList();
	}

	private static String tail(Path log) throws IOException {
		List<String> lines = lines(log);
		return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

}
