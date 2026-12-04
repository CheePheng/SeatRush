package dev.seatrush.engine.payments;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ports (ARCHITECTURE.md D37, Section 9): the API port serves no bank or callback route, and the
 * bank's port nothing else; the bank's connector accepts connections on 127.0.0.1 only. Ports are
 * random here; the connector and the filter are the shipped ones ({@code ShippedSettingsTests}
 * checks the shipped port, 8090).
 */
class PortTests extends PaymentTestSupport {

	private static final String NOT_FOUND = "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404}";

	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

	@Test
	void theBankAndItsCallbackRouteAnswer404OnTheApiPort() throws Exception {
		UUID key = UUID.randomUUID();
		String charge = "{\"key\":\"" + key + "\",\"showId\":\"" + UUID.randomUUID()
				+ "\",\"payerRef\":\"p\",\"amountCoins\":48}";
		List<HttpResponse<String>> answers = List.of(get(this.apiPort, "/bank/charges/" + key),
				post(this.apiPort, "/bank/charges", charge), post(this.apiPort, "/bank/charges/" + key + "/void", "{}"),
				post(this.apiPort, "/bank/charges/" + key + "/refund", "{}"),
				get(this.apiPort, "/bank/payers/p/charges?show=" + UUID.randomUUID()),
				post(this.apiPort, "/callbacks/pretend-bank", "{}"), get(this.apiPort, "/error"),
				get(this.apiPort, "/api/v1/../../bank/charges/" + key), get(this.apiPort, "/"));
		for (HttpResponse<String> answer : answers) {
			assertThat(answer.statusCode()).as(answer.uri().toString()).isEqualTo(404);
			assertThat(answer.body()).as(answer.uri().toString()).isEqualTo(NOT_FOUND);
		}
		// The filter answered: nothing reached the bank.
		assertThat(bankRow(key)).isEmpty();
		System.out.println("payments: " + answers.size() + " bank and callback routes answered 404 on the API port");
	}

	@Test
	void theBanksPortServesTheBankAndItsCallbackRouteOnly() throws Exception {
		int bankPort = this.bankConnector.localPort();
		UUID key = UUID.randomUUID();
		for (String path : List.of("/api/v1/status", "/api/v1/shows", "/api/v1/shows/" + key + "/state",
				"/api/v1/test/crowds", "/error", "/actuator/health", "/actuator/engine", "/",
				"/bank/charges/../../api/v1/status", "/bank/%63harges/" + key)) {
			HttpResponse<String> answer = get(bankPort, path);
			assertThat(answer.statusCode()).as(path).isEqualTo(404);
			assertThat(answer.body()).as(path).isEqualTo(NOT_FOUND);
		}
		// The bank's own routes are served: an unknown key is the bank's own 404.
		HttpResponse<String> unknown = get(bankPort, "/bank/charges/" + key);
		assertThat(unknown.statusCode()).isEqualTo(404);
		assertThat(unknown.body()).isEqualTo("{\"error\":\"no_such_charge\"}");
		// And the callback route: not an event, the route's own 400.
		assertThat(post(bankPort, "/callbacks/pretend-bank", "{}").statusCode()).isEqualTo(400);
	}

	@Test
	void theBanksPortAcceptsConnectionsOnTheLoopbackAddressOnly() throws Exception {
		int bankPort = this.bankConnector.localPort();
		assertThat(this.bankConnector.boundAddress()).isEqualTo("127.0.0.1");
		assertThat(connects(InetAddress.getByName("127.0.0.1"), bankPort)).isTrue();
		// [::1] refused by the bank's port proves something only where [::1] works: the API port, which
		// listens on every address, must accept it (from M3's second review: on a host without IPv6
		// loopback, such as some CI containers, the refusal alone passed without testing anything).
		InetAddress ipv6Loopback = InetAddress.getByName("::1");
		assertThat(connects(ipv6Loopback, this.apiPort)).as("[::1] on the API port: does this host have IPv6 loopback?")
			.isTrue();
		assertThat(connects(ipv6Loopback, bankPort)).as("[::1]").isFalse();
		// The machine's own addresses are not printed: they say where it is. Only their kinds.
		List<String> refused = new ArrayList<>();
		int unreachable = 0;
		for (InetAddress address : nonLoopbackAddresses()) {
			// The API port listens on every address: where it connects, the address itself works.
			if (!connects(address, this.apiPort)) {
				unreachable++;
				continue;
			}
			assertThat(connects(address, bankPort)).as("a non-loopback address").isFalse();
			refused.add((address instanceof Inet6Address) ? "IPv6" : "IPv4");
		}
		System.out.println("payments: the bank's port " + bankPort + " accepted 127.0.0.1 and refused [::1] and "
				+ refused.size() + " other addresses of this machine " + refused + ", each of which (and [::1]) the API port "
				+ this.apiPort + " accepted; " + unreachable + " not reachable for either");
		assertThat(refused).as("a non-loopback address of this machine to try").isNotEmpty();
	}

	private static List<InetAddress> nonLoopbackAddresses() throws SocketException {
		List<InetAddress> addresses = new ArrayList<>();
		for (NetworkInterface face : NetworkInterface.networkInterfaces().toList()) {
			if (!face.isUp() || face.isLoopback()) {
				continue;
			}
			for (InetAddress address : face.inetAddresses().toList()) {
				if (!address.isLoopbackAddress() && !(address instanceof Inet6Address six && six.isLinkLocalAddress())) {
					addresses.add(address);
				}
			}
		}
		return addresses;
	}

	private static boolean connects(InetAddress address, int port) {
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress(address, port), 2_000);
			return true;
		}
		catch (ConnectException | SocketTimeoutException ex) {
			return false;
		}
		catch (IOException ex) {
			return false;
		}
	}

	private HttpResponse<String> get(int port, String path) throws Exception {
		return this.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
				HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(int port, String path, String json) throws Exception {
		return this.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), HttpResponse.BodyHandlers.ofString());
	}

}
