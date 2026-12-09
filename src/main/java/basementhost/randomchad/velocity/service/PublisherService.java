package basementhost.randomchad.velocity.service;

import basementhost.randomchad.storage.MariaDb;
import basementhost.randomchad.velocity.config.ProxyConfig;
import basementhost.randomchad.velocity.config.SharedSnapshot;
import basementhost.randomchad.velocity.lang.Messages;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class PublisherService implements AutoCloseable {
	private final Path configPath;
	private final Logger logger;
	private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
		Thread thread = new Thread(task, "ChadChatVelocity-config");
		thread.setDaemon(true);
		return thread;
	});
	private volatile Messages messages = new Messages("en_us");
	private SharedSnapshot schema;
	private ConfigPublisher publisher;
	private boolean heartbeatFailed;

	public PublisherService(Path dataDirectory, Logger logger) {
		this.configPath = dataDirectory.resolve("config.yml");
		this.logger = logger;
	}

	public void start() {
		worker.execute(this::initialize);
	}

	private void initialize() {
		try {
			Files.createDirectories(configPath.getParent());
			if (Files.notExists(configPath)) {
				try (var template = resource("/config.yml")) {
					Files.copy(template, configPath);
				}
			}
			try (var defaults = resource("/chadchat-paper-defaults.yml")) {
				schema = new SharedSnapshot(defaults);
			}
			var initial = readConfig();
			if (!initial.bootstrap().enabled()) {
				logger.info("ChadChatVelocity is ready. Enable cross-server in config.yml and restart to publish.");
				return;
			}
			publisher = new ConfigPublisher(initial.bootstrap(), schema);
			worker.scheduleWithFixedDelay(this::heartbeat, 0, initial.bootstrap().pollSeconds(), TimeUnit.SECONDS);
		} catch (IllegalArgumentException e) {
			logger.warn("ChadChatVelocity could not start configuration publishing: {}", e.getMessage());
		} catch (IOException e) {
			logger.warn("ChadChatVelocity could not load its configuration files.");
		}
	}

	public String message(String key) {
		return messages.get(key);
	}

	public void execute(Action action, long version, Consumer<String> reply) {
		if (worker.isShutdown()) {
			return;
		}
		worker.execute(() -> {
			String result;
			try {
				result = run(action, version);
			} catch (IllegalArgumentException e) {
				result = messages.get("rejected", e.getMessage());
			} catch (IOException e) {
				result = messages.get("unreadable");
			} catch (SQLException e) {
				result = messages.get(MariaDb.isDeadlock(e) ? "busy" : "database-error", e.getSQLState());
			}
			reply.accept(result);
		});
	}

	private String run(Action action, long version) throws IOException, SQLException {
		ProxyConfig current = readConfig();
		if (schema == null) {
			return messages.get("restart-required");
		}
		if (action == Action.VALIDATE) {
			schema.prepare(current.contents());
			if (current.bootstrap().enabled()) {
				current.bootstrap().openDatabase();
			}
			return messages.get("validated");
		}
		if (!current.bootstrap().enabled() && publisher == null) {
			return messages.get("disabled");
		}
		if (publisher == null || !publisher.matches(current.bootstrap())) {
			return messages.get("restart-required");
		}
		return switch (action) {
			case STATUS -> {
				var status = publisher.status();
				yield messages.get("status", status.group(), status.proxyId(),
						status.publisherId() == null ? "-" : status.publisherId(), status.version());
			}
			case PUBLISH -> messages.get("published", publisher.publish(current));
			case ROLLBACK -> messages.get("rolled-back", version, publisher.rollback(current, version));
			case VALIDATE -> throw new AssertionError("VALIDATE is handled before opening a database");
		};
	}

	private ProxyConfig readConfig() throws IOException {
		ProxyConfig config = ProxyConfig.load(configPath);
		messages = new Messages(config.language());
		return config;
	}

	private void heartbeat() {
		try {
			publisher.status();
			if (heartbeatFailed) {
				logger.info("ChadChatVelocity configuration sync recovered.");
				heartbeatFailed = false;
			}
		} catch (SQLException | IllegalArgumentException e) {
			if (!heartbeatFailed && !worker.isShutdown()) {
				String detail = e instanceof SQLException sql ? sql.getSQLState() : e.getMessage();
				logger.warn("ChadChatVelocity could not update its configuration sync status: {}", detail);
				heartbeatFailed = true;
			}
		}
	}

	private static InputStream resource(String path) throws IOException {
		var stream = PublisherService.class.getResourceAsStream(path);
		if (stream == null) {
			throw new IOException("Missing bundled resource");
		}
		return stream;
	}

	@Override
	public void close() {
		worker.shutdownNow();
	}

	public enum Action {
		STATUS, VALIDATE, PUBLISH, ROLLBACK
	}
}
