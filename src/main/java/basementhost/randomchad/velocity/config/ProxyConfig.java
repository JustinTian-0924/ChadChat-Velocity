package basementhost.randomchad.velocity.config;

import basementhost.randomchad.storage.MariaDb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

public record ProxyConfig(String language, Bootstrap bootstrap, Map<String, Object> contents) {
	private static final Set<String> SSL_MODES = Set.of("disable", "trust", "verify-ca", "verify-full");

	public static ProxyConfig load(Path path) throws IOException {
		try (var input = Files.newInputStream(path)) {
			Map<String, Object> yaml = YamlFiles.read(input);
			var sql = section(yaml, "mysql_settings");
			var proxy = section(yaml, "cross-server");

			String lang = string(yaml, "language", "en_us");
			if (!lang.equals("en_us") && !lang.equals("zh_cn")) {
				throw new IllegalArgumentException("language must be en_us or zh_cn");
			}
			Object enabled = proxy.getOrDefault("enabled", false);
			if (!(enabled instanceof Boolean active)) {
				throw new IllegalArgumentException("cross-server.enabled must be a boolean");
			}
			String group = identifier(proxy, "server-group", "main");
			String id = identifier(proxy, "server-id", "proxy-main");
			String ssl = string(sql, "ssl-mode", "disable");
			if (!SSL_MODES.contains(ssl)) {
				throw new IllegalArgumentException("Invalid mysql_settings.ssl-mode");
			}
			Bootstrap bootstrap = new Bootstrap(active, group, id, integer(proxy, "priority", 100,
					Integer.MIN_VALUE, Integer.MAX_VALUE),
					integer(proxy, "poll-interval-seconds", 5, 1, 300), string(sql, "host", "").strip(),
					integer(sql, "port", 3306, 1, 65535), string(sql, "database", "").strip(),
					string(sql, "user", "").strip(), string(sql, "password", ""), ssl);
			return new ProxyConfig(lang, bootstrap, contentsOf(yaml));
		}
	}

	private static Map<String, Object> contentsOf(Map<String, Object> yaml) {
		// Keep local startup values out of the draft passed to the snapshot validator.
		yaml.remove("language");
		yaml.remove("cross-server");
		yaml.remove("mysql_settings");
		return Collections.unmodifiableMap(yaml);
	}

	private static Map<String, Object> section(Map<String, Object> yaml, String key) {
		return yaml.containsKey(key) ? YamlFiles.mapping(yaml.get(key), key) : Map.of();
	}

	private static String string(Map<String, Object> values, String key, String fallback) {
		if (values.getOrDefault(key, fallback) instanceof String text) {
			return text;
		}
		throw new IllegalArgumentException(key + " must be a string");
	}

	private static String identifier(Map<String, Object> values, String key, String fallback) {
		String text = string(values, key, fallback).strip();
		if (!text.matches("[A-Za-z0-9_.-]{1,64}")) {
			throw new IllegalArgumentException("Invalid cross-server." + key);
		}
		return text;
	}

	private static int integer(Map<String, Object> values, String key, int fallback, int min, int max) {
		if (values.getOrDefault(key, fallback) instanceof Integer number && number >= min && number <= max) {
			return number;
		}
		throw new IllegalArgumentException("Invalid integer: " + key);
	}

	public record Bootstrap(boolean enabled, String group, String serverId, int priority, int pollSeconds,
							String host, int port, String database, String user, String password, String sslMode) {
		public MariaDb openDatabase() {
			return new MariaDb(host, port, database, user, password, sslMode);
		}
	}
}
