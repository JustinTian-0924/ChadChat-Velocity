package basementhost.randomchad.storage;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public final class ConfigSyncStore {
	private final MariaDb database;
	private final String group;
	private final String serverId;
	private final String sessionId = UUID.randomUUID().toString();
	private final int priority;
	private final boolean candidate;
	private final int leaseSeconds;
	private boolean initialized;

	public ConfigSyncStore(MariaDb database, String group, String serverId, int priority,
						   boolean candidate, int pollSeconds) {
		this.database = database;
		this.group = group;
		this.serverId = serverId;
		this.priority = priority;
		this.candidate = candidate;
		this.leaseSeconds = Math.max(15, pollSeconds * 3);
	}

	private void initialize() throws SQLException {
		if (initialized) {
			return;
		}
		try (var connection = database.connect(); var sql = connection.createStatement()) {
			sql.executeUpdate("""
				CREATE TABLE IF NOT EXISTS chadchat_config_head (
					server_group VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
					version BIGINT NOT NULL DEFAULT 0, source_id VARCHAR(64) NULL,
					source_digest CHAR(64) NULL, pinned BOOLEAN NOT NULL DEFAULT FALSE
				) ENGINE=InnoDB
				""");
			sql.executeUpdate("""
				CREATE TABLE IF NOT EXISTS chadchat_config_member (
					server_group VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
					server_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
					session_id CHAR(36) NOT NULL, priority INT NOT NULL, candidate BOOLEAN NOT NULL,
					expires_at DATETIME(6) NOT NULL,
					PRIMARY KEY (server_group, server_id)
				) ENGINE=InnoDB
				""");
			sql.executeUpdate("""
				CREATE TABLE IF NOT EXISTS chadchat_config_snapshot (
					server_group VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
					version BIGINT NOT NULL, publisher VARCHAR(64) NOT NULL,
					payload MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
					created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
					PRIMARY KEY (server_group, version)
				) ENGINE=InnoDB
				""");
			sql.executeUpdate("""
				CREATE TABLE IF NOT EXISTS chadchat_config_managed (
					server_group VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
					version BIGINT NOT NULL, payload MEDIUMTEXT CHARACTER SET utf8mb4 NOT NULL,
					PRIMARY KEY (server_group, version)
				) ENGINE=InnoDB
				""");
		}
		initialized = true;
	}

	public Poll poll(long seenVersion, String localPayload, String digest, boolean publish) throws SQLException {
		return poll(seenVersion, localPayload, digest, publish, null);
	}

	public long publishManaged(String payload, String digest, String managedPayload) throws SQLException {
		return poll(Long.MAX_VALUE, payload, digest, true, managedPayload).version();
	}

	private Poll poll(long seenVersion, String localPayload, String digest, boolean publish, String managedPayload)
			throws SQLException {
		initialize();
		return database.transactionRetryingDeadlocks(connection -> {
			Head head = lockHead(connection);
			heartbeat(connection);
			String leader = getLeader(connection);
			long version = head.version();
			boolean isLeader = serverId.equals(leader);
			if (publish && !isLeader) {
				throw new IllegalArgumentException("Only the elected server can publish");
			}
			if (isLeader && localPayload != null && (publish || !head.pinned()
					&& (!serverId.equals(head.sourceId()) || !digest.equals(head.sourceDigest())))) {
				version = publish(connection, head, new Snapshot(localPayload, managedPayload), digest, false);
			}
			Snapshot snapshot = version > seenVersion ? readSnapshot(connection, version) : null;
			return new Poll(leader, version, snapshot == null ? null : snapshot.payload(),
					snapshot == null ? null : snapshot.managedPayload());
		});
	}

	public long rollback(long oldVersion, Consumer<String> validate) throws SQLException {
		return rollback(oldVersion, (base, managed) -> validate.accept(base));
	}

	public long rollback(long oldVersion, BiConsumer<String, String> validate) throws SQLException {
		initialize();
		return database.transactionRetryingDeadlocks(connection -> {
			Head head = lockHead(connection);
			heartbeat(connection);
			if (!serverId.equals(getLeader(connection))) {
				throw new IllegalArgumentException("Only the elected server can roll back");
			}
			Snapshot snapshot = readSnapshot(connection, oldVersion);
			if (snapshot == null) {
				throw new IllegalArgumentException("Snapshot version does not exist");
			}
			validate.accept(snapshot.payload(), snapshot.managedPayload());
			return publish(connection, head, snapshot, head.sourceDigest(), true);
		});
	}

	private Head lockHead(Connection connection) throws SQLException {
		// Acquire the write lock directly for an existing group to avoid a shared-to-exclusive upgrade.
		try (var insert = connection.prepareStatement("""
				INSERT INTO chadchat_config_head (server_group) VALUES (?)
				ON DUPLICATE KEY UPDATE version = version
				""")) {
			insert.setString(1, group);
			insert.executeUpdate();
		}
		try (var query = connection.prepareStatement("""
				SELECT version, source_id, source_digest, pinned FROM chadchat_config_head
				WHERE server_group = ? FOR UPDATE
				""")) {
			query.setString(1, group);
			try (ResultSet rows = query.executeQuery()) {
				rows.next();
				return new Head(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getBoolean(4));
			}
		}
	}

	private void heartbeat(Connection connection) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT session_id FROM chadchat_config_member WHERE server_group = ? AND server_id = ?
				AND expires_at > CURRENT_TIMESTAMP(6)
				""")) {
			query.setString(1, group);
			query.setString(2, serverId);
			try (var rows = query.executeQuery()) {
				if (rows.next() && !sessionId.equals(rows.getString(1))) {
					throw new IllegalArgumentException("Another active server is using this server-id");
				}
			}
		}
		try (var update = connection.prepareStatement("""
				INSERT INTO chadchat_config_member (server_group, server_id, session_id, priority, candidate, expires_at)
				VALUES (?, ?, ?, ?, ?, TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)))
				ON DUPLICATE KEY UPDATE session_id = VALUES(session_id), priority = VALUES(priority),
					candidate = VALUES(candidate), expires_at = VALUES(expires_at)
				""")) {
			update.setString(1, group);
			update.setString(2, serverId);
			update.setString(3, sessionId);
			update.setInt(4, priority);
			update.setBoolean(5, candidate);
			update.setInt(6, leaseSeconds);
			update.executeUpdate();
		}
	}

	private String getLeader(Connection connection) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT server_id FROM chadchat_config_member WHERE server_group = ? AND candidate
				AND expires_at > CURRENT_TIMESTAMP(6) ORDER BY priority DESC, server_id ASC LIMIT 1
				""")) {
			query.setString(1, group);
			try (var rows = query.executeQuery()) {
				return rows.next() ? rows.getString(1) : null;
			}
		}
	}

	private long publish(Connection connection, Head head, Snapshot snapshot, String digest, boolean pinned)
			throws SQLException {
		long version = Math.incrementExact(head.version());
		try (var insert = connection.prepareStatement("""
				INSERT INTO chadchat_config_snapshot (server_group, version, publisher, payload)
				VALUES (?, ?, ?, ?)
				"""); var update = connection.prepareStatement("""
				UPDATE chadchat_config_head SET version = ?, source_id = ?, source_digest = ?, pinned = ?
				WHERE server_group = ?
				""")) {
			insert.setString(1, group);
			insert.setLong(2, version);
			insert.setString(3, serverId);
			insert.setString(4, snapshot.payload());
			insert.executeUpdate();
			if (snapshot.managedPayload() != null) {
				writeManagedSnapshot(connection, version, snapshot.managedPayload());
			}
			update.setLong(1, version);
			update.setString(2, serverId);
			update.setString(3, digest);
			update.setBoolean(4, pinned);
			update.setString(5, group);
			update.executeUpdate();
		}
		return version;
	}

	private void writeManagedSnapshot(Connection connection, long version, String payload) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO chadchat_config_managed (server_group, version, payload) VALUES (?, ?, ?)
				""")) {
			insert.setString(1, group);
			insert.setLong(2, version);
			insert.setString(3, payload);
			insert.executeUpdate();
		}
	}

	private Snapshot readSnapshot(Connection connection, long version) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT base.payload, managed.payload
				FROM chadchat_config_snapshot base LEFT JOIN chadchat_config_managed managed
					ON base.server_group = managed.server_group AND base.version = managed.version
				WHERE base.server_group = ? AND base.version = ?
				""")) {
			query.setString(1, group);
			query.setLong(2, version);
			try (var rows = query.executeQuery()) {
				return rows.next() ? new Snapshot(rows.getString(1), rows.getString(2)) : null;
			}
		}
	}

	private record Snapshot(String payload, String managedPayload) {}

	private record Head(long version, String sourceId, String sourceDigest, boolean pinned) {}

	public record Poll(String leader, long version, String payload, String managedPayload) {}
}
