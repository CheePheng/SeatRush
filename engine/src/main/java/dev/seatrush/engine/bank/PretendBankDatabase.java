package dev.seatrush.engine.bank;

import java.sql.SQLException;
import java.util.Objects;
import java.util.function.Supplier;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pretend Bank's own pool of 3 connections (ARCHITECTURE.md D13), to the same PostgreSQL as the
 * engine, for its schema {@code bank}. With its own pool, a busy engine cannot starve the bank's
 * handlers into real timeouts.
 *
 * <p>The pool, its transaction manager and its template are not Spring beans: a second
 * {@code DataSource} or transaction manager bean would switch off Spring Boot's configuration of
 * the engine's own. The pool opens its first connection when the bank first needs one, and closes
 * with the engine.
 */
@Component
public class PretendBankDatabase implements DisposableBean {

	/** The bank's pool size (D13). */
	public static final int POOL_SIZE = 3;

	private final HikariDataSource pool;

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	public PretendBankDatabase(DataSource engineDataSource) throws SQLException {
		HikariDataSource engine = engineDataSource.unwrap(HikariDataSource.class);
		// The no-argument constructor starts the pool on the first getConnection(), not here.
		HikariDataSource bank = new HikariDataSource();
		bank.setJdbcUrl(engine.getJdbcUrl());
		bank.setUsername(engine.getUsername());
		bank.setPassword(engine.getPassword());
		bank.setMaximumPoolSize(POOL_SIZE);
		bank.setMinimumIdle(POOL_SIZE);
		bank.setPoolName("pretend-bank");
		this.pool = bank;
		this.jdbc = JdbcClient.create(bank);
		this.transactions = new TransactionTemplate(new JdbcTransactionManager(bank));
	}

	/** Statements on the bank's pool. */
	public JdbcClient jdbc() {
		return this.jdbc;
	}

	/** Runs {@code work} in one transaction on the bank's pool. */
	public <T> T inTransaction(Supplier<T> work) {
		return Objects.requireNonNull(this.transactions.execute((status) -> work.get()));
	}

	/** The pool's largest size, for tests. */
	public int maximumPoolSize() {
		return this.pool.getMaximumPoolSize();
	}

	@Override
	public void destroy() {
		this.pool.close();
	}

}
