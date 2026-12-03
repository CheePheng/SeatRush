package dev.seatrush.engine.payments;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The money part of the end-of-show check (ARCHITECTURE.md 6.4, 6.6), in SQL: it compares Pretend
 * Bank's ledger ({@code bank.charges}, {@code bank.refunds}) with the engine's tickets instead of
 * trusting the code that wrote them. The two ledgers have no foreign keys between them; they meet
 * only where the bank's key equals the engine's payment id.
 *
 * <p>A net charge is a charge the bank has not refunded (a void is no charge). Every ticket has
 * exactly one net charge at the price, from its own buyer ({@code ticketsWithoutOneCharge}); no buyer
 * has two or more net charges ({@code chargedTwice}; a buyer has at most one ticket); every charge
 * has a ticket or a refund ({@code chargesWithoutTicketOrRefund}). Changed after M3's second review:
 * {@code chargedTwice} counted buyers whose net charges exceeded the price times their tickets, so a
 * buyer charged once without a ticket counted as charged twice. The first and third counts together
 * still give that rule: with both at 0, each net charge is the price, from the buyer of a ticket of
 * its own. M4 runs it, with the seat part, once the reconciler has settled the show's payments.
 */
@Component
public class MoneyCheck {

	static final String MONEY_LEDGER = """
			WITH charges AS (
			  SELECT c.id, c.key, c.payer_ref, c.amount_coins,
			         EXISTS (SELECT 1 FROM bank.refunds r WHERE r.charge_id = c.id) AS refunded
			    FROM bank.charges c
			   WHERE c.show_id = :showId AND c.status <> 'VOIDED'
			), net AS (
			  SELECT id, key, payer_ref, amount_coins FROM charges WHERE NOT refunded
			), show_tickets AS (
			  SELECT seat_id, buyer_id, payment_id FROM tickets WHERE show_id = :showId
			)
			SELECT (SELECT count(*) FROM charges) AS charges,
			       (SELECT count(*) FROM show_tickets) AS tickets,
			       (SELECT count(*) FROM charges WHERE refunded) AS refunds,
			       (SELECT count(*) FROM (SELECT n.payer_ref FROM net n GROUP BY n.payer_ref HAVING count(*) >= 2)
			                         AS twice) AS charged_twice,
			       (SELECT count(*) FROM net n
			         WHERE NOT EXISTS (SELECT 1 FROM show_tickets t WHERE t.payment_id = n.key))
			           AS charges_without_ticket_or_refund,
			       (SELECT count(*) FROM show_tickets t
			         WHERE (SELECT count(*) FROM net n
			                 WHERE n.key = t.payment_id AND n.amount_coins = :price AND n.payer_ref = t.buyer_id::text) <> 1)
			           AS tickets_without_one_charge""";

	private static final Logger logger = LoggerFactory.getLogger(MoneyCheck.class);

	private final JdbcClient jdbc;

	private final PaymentSettings settings;

	public MoneyCheck(JdbcClient jdbc, PaymentSettings settings) {
		this.jdbc = jdbc;
		this.settings = settings;
	}

	/** Checks a show's money, and logs one line with the show id if anything is wrong. */
	public MoneyCheckResult check(UUID showId) {
		MoneyCheckResult result = this.jdbc.sql(MONEY_LEDGER)
			.param("showId", showId)
			.param("price", this.settings.priceCoins())
			.query((rs, row) -> new MoneyCheckResult(rs.getLong("charges"), rs.getLong("tickets"),
					rs.getLong("refunds"), rs.getLong("charged_twice"), rs.getLong("charges_without_ticket_or_refund"),
					rs.getLong("tickets_without_one_charge")))
			.single();
		if (!result.clean()) {
			logger.warn("Show {}: the money check found a problem: {}", showId, result);
		}
		return result;
	}

}
