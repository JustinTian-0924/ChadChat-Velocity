package basementhost.randomchad.storage;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public final class AiGatewayStore {
	private final MariaDb database;
	private final String group;
	private final Semaphore requests = new Semaphore(8);
	private boolean initialized;

	public AiGatewayStore(MariaDb database, String group) {
		this.database = database;
		this.group = group;
	}

	private synchronized void initialize() throws SQLException {
		if (initialized) {
			return;
		}
		try (var connection = database.connect(); var sql = connection.createStatement()) {
			sql.executeUpdate("""
				CREATE TABLE IF NOT EXISTS chadchat_ai_request (
					server_group VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
					request_id CHAR(36) CHARACTER SET ascii NOT NULL,
					state CHAR(1) CHARACTER SET ascii NOT NULL DEFAULT 'P',
					payload MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
					result MEDIUMTEXT CHARACTER SET utf8mb4 NULL,
					created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
					expires_at DATETIME(6) NOT NULL,
					PRIMARY KEY (server_group, request_id),
					INDEX ai_pending (server_group, state, created_at, request_id),
					INDEX ai_expiry (server_group, expires_at)
				) ENGINE=InnoDB
				""");
		}
		initialized = true;
	}

	public String request(AiGatewayRequest request, int timeoutMillis) throws IOException {
		if (!requests.tryAcquire()) {
			throw new IOException("The AI gateway is busy");
		}
		String id = UUID.randomUUID().toString();
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
		try {
			initialize();
			try (Connection connection = database.connect()) {
				try {
					enqueue(connection, id, request, timeoutMillis);
					return awaitResult(connection, id, deadline);
				} finally {
					remove(connection, id);
				}
			}
		} catch (SQLException e) {
			throw new IOException("AI gateway database operation failed", e);
		} finally {
			requests.release();
		}
	}

	private void enqueue(Connection connection, String id, AiGatewayRequest request, int timeoutMillis)
			throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO chadchat_ai_request (server_group, request_id, payload, expires_at)
				VALUES (?, ?, ?, TIMESTAMPADD(MICROSECOND, ?, CURRENT_TIMESTAMP(6)))
				""")) {
			insert.setString(1, group);
			insert.setString(2, id);
			insert.setString(3, request.encode());
			insert.setLong(4, timeoutMillis * 1000L);
			insert.executeUpdate();
		}
	}

	private String awaitResult(Connection connection, String id, long deadline) throws SQLException, IOException {
		try (var query = connection.prepareStatement("""
				SELECT state, result FROM chadchat_ai_request
				WHERE server_group = ? AND request_id = ? AND expires_at > CURRENT_TIMESTAMP(6)
				""")) {
			query.setString(1, group);
			query.setString(2, id);
			while (System.nanoTime() < deadline) {
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						break;
					}
					switch (rows.getString(1)) {
						case "D" -> {
							String result = rows.getString(2);
							if (result == null || result.length() > AiGatewayRequest.MAX_RESULT) {
								throw new IOException("Invalid AI gateway result");
							}
							return result;
						}
						case "F" -> throw new IOException("The AI gateway could not complete the request");
						default -> { }
					}
				}
				try {
					Thread.sleep(150);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException("AI gateway request interrupted", e);
				}
			}
		}
		throw new SocketTimeoutException("AI gateway request expired");
	}

	private void remove(Connection connection, String id) {
		try (var delete = connection.prepareStatement("""
				DELETE FROM chadchat_ai_request WHERE server_group = ? AND request_id = ?
				""")) {
			delete.setString(1, group);
			delete.setString(2, id);
			delete.executeUpdate();
		} catch (SQLException ignored) {
			// A later cleanup removes expired requests after a connection failure.
		}
	}

	public Job claim() throws SQLException {
		initialize();
		return database.transactionRetryingDeadlocks(connection -> {
			try (var query = connection.prepareStatement("""
					SELECT request_id, payload, TIMESTAMPDIFF(MICROSECOND, CURRENT_TIMESTAMP(6), expires_at)
					FROM chadchat_ai_request
					WHERE server_group = ? AND state = 'P' AND expires_at > CURRENT_TIMESTAMP(6)
					ORDER BY created_at, request_id LIMIT 1 FOR UPDATE
					""")) {
				query.setString(1, group);
				Job job;
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						return null;
					}
					job = new Job(rows.getString(1), rows.getString(2), rows.getLong(3) / 1000);
				}
				try (var update = connection.prepareStatement("""
						UPDATE chadchat_ai_request SET state = 'R', payload = ''
						WHERE server_group = ? AND request_id = ?
						""")) {
					update.setString(1, group);
					update.setString(2, job.id());
					update.executeUpdate();
				}
				return job;
			}
		});
	}

	public void finish(Job job, String result) throws SQLException {
		if (result != null && result.length() > AiGatewayRequest.MAX_RESULT) {
			result = null;
		}
		try (var connection = database.connect(); var update = connection.prepareStatement("""
				UPDATE chadchat_ai_request SET state = ?, result = ?
				WHERE server_group = ? AND request_id = ? AND state = 'R' AND expires_at > CURRENT_TIMESTAMP(6)
				""")) {
			update.setString(1, result == null ? "F" : "D");
			update.setString(2, result);
			update.setString(3, group);
			update.setString(4, job.id());
			update.executeUpdate();
		}
	}

	public void pruneExpired() throws SQLException {
		initialize();
		try (var connection = database.connect(); var delete = connection.prepareStatement("""
				DELETE FROM chadchat_ai_request WHERE server_group = ? AND expires_at <= CURRENT_TIMESTAMP(6)
				""")) {
			delete.setString(1, group);
			delete.executeUpdate();
		}
	}

	public record Job(String id, String payload, long remainingMillis) {}
}
