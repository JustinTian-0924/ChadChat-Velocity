package basementhost.randomchad.velocity.service;

import basementhost.randomchad.storage.ConfigSyncStore;
import basementhost.randomchad.storage.ManagedConfig;
import basementhost.randomchad.velocity.config.ProxyConfig;
import basementhost.randomchad.velocity.config.SharedSnapshot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.HexFormat;

public final class ConfigPublisher {
	private final ProxyConfig.Bootstrap bootstrap;
	private final SharedSnapshot schema;
	private final ConfigSyncStore store;
	private long observedVersion;
	private boolean gatewayEnabled;

	public ConfigPublisher(ProxyConfig.Bootstrap bootstrap, SharedSnapshot schema) {
		this.bootstrap = bootstrap;
		this.schema = schema;
		this.store = new ConfigSyncStore(bootstrap.openDatabase(), bootstrap.group(), bootstrap.serverId(),
				bootstrap.priority(), true, bootstrap.pollSeconds());
	}

	public boolean matches(ProxyConfig.Bootstrap current) {
		return bootstrap.equals(current);
	}

	public synchronized Status status() throws SQLException {
		// A heartbeat advertises the proxy as a candidate without publishing a draft.
		var poll = store.poll(observedVersion, null, null, false);
		if (poll.version() != observedVersion) {
			gatewayEnabled = false;
			if (poll.version() > observedVersion) {
				try {
					gatewayEnabled = enablesGateway(poll.managedPayload());
				} catch (IllegalArgumentException ignored) {
					// A malformed publication must never activate the gateway.
				}
			}
			observedVersion = poll.version();
		}
		return new Status(bootstrap.group(), bootstrap.serverId(), poll.leader(), poll.version(), gatewayEnabled);
	}

	public long publish(ProxyConfig draft) throws SQLException {
		return publish(draft, false);
	}

	public long publish(ProxyConfig draft, boolean gatewayReady) throws SQLException {
		checkTarget(draft);
		var publication = schema.prepare(draft.contents());
		checkGateway(publication.managedPayload(), gatewayReady);
		String digestInput = publication.managedPayload() == null
				? publication.payload() : publication.payload() + "\n" + publication.managedPayload();
		return store.publishManaged(publication.payload(), digest(digestInput), publication.managedPayload());
	}

	public long rollback(ProxyConfig draft, long version) throws SQLException {
		return rollback(draft, version, false);
	}

	public long rollback(ProxyConfig draft, long version, boolean gatewayReady) throws SQLException {
		checkTarget(draft);
		return store.rollback(version, (payload, managedPayload) -> {
			schema.validate(payload);
			checkGateway(managedPayload, gatewayReady);
		});
	}

	public static void checkGateway(String managedPayload, boolean gatewayReady) {
		if (enablesGateway(managedPayload) && !gatewayReady) {
			throw new IllegalArgumentException("Enable the AI gateway in ai-gateway.yml and restart Velocity before publishing");
		}
	}

	private static boolean enablesGateway(String managedPayload) {
		return Boolean.TRUE.equals(ManagedConfig.decode(managedPayload).settings().get("ai-gateway.enabled"));
	}

	private void checkTarget(ProxyConfig draft) {
		if (!matches(draft.bootstrap())) {
			throw new IllegalArgumentException("Restart the proxy to apply changes to database or sync identity");
		}
	}

	private static String digest(String payload) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(payload.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	public record Status(String group, String proxyId, String publisherId, long version, boolean gatewayEnabled) {}
}
