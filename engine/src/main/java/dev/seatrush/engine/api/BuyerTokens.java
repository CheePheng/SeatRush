package dev.seatrush.engine.api;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.jspecify.annotations.Nullable;

import org.springframework.stereotype.Component;

/**
 * Buyer tokens (ARCHITECTURE.md Section 5, 11): {@code {buyerId}.{mac}}, where {@code mac} is the
 * HMAC-SHA256 of the buyer id under a key the engine makes at each start and keeps only in memory.
 * Nothing about a token is stored: a token is checked by computing its mac again, and a stored
 * {@code POST /shows} answer, kept without its token, gets it back the same way. A restart makes a new
 * key, so the old tokens no longer pass, and their shows are gone with the database (D6).
 */
@Component
public class BuyerTokens {

	private static final String ALGORITHM = "HmacSHA256";

	private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();

	private final SecretKeySpec key;

	public BuyerTokens() {
		byte[] secret = new byte[32];
		new SecureRandom().nextBytes(secret);
		this.key = new SecretKeySpec(secret, ALGORITHM);
	}

	/** The buyer's token. */
	public String token(UUID buyerId) {
		return buyerId + "." + mac(buyerId);
	}

	/**
	 * The buyer a token names, if its mac is right.
	 * @param token as the client sent it, or null
	 */
	public Optional<UUID> verify(@Nullable String token) {
		if (token == null) {
			return Optional.empty();
		}
		int dot = token.indexOf('.');
		if (dot <= 0 || dot != token.lastIndexOf('.')) {
			return Optional.empty();
		}
		String id = token.substring(0, dot);
		UUID buyerId;
		try {
			buyerId = UUID.fromString(id);
		}
		catch (IllegalArgumentException ex) {
			return Optional.empty();
		}
		// UUID.fromString takes forms such as "1-2-3-4-5"; only the canonical one is a token's.
		if (!buyerId.toString().equals(id)) {
			return Optional.empty();
		}
		byte[] sent = token.substring(dot + 1).getBytes(StandardCharsets.US_ASCII);
		byte[] expected = mac(buyerId).getBytes(StandardCharsets.US_ASCII);
		return MessageDigest.isEqual(sent, expected) ? Optional.of(buyerId) : Optional.empty();
	}

	private String mac(UUID buyerId) {
		try {
			Mac mac = Mac.getInstance(ALGORITHM);
			mac.init(this.key);
			return BASE64.encodeToString(mac.doFinal(buyerId.toString().getBytes(StandardCharsets.US_ASCII)));
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException("Every Java platform has " + ALGORITHM, ex);
		}
	}

}
