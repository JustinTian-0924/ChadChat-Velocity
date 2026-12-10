package basementhost.randomchad.velocity.config;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public record AiGatewaySettings(boolean enabled, Profile translation, Profile moderation) {
	public static AiGatewaySettings load(Path file) throws IOException {
		Map<String, Object> yaml;
		try (var input = Files.newInputStream(file)) {
			yaml = YamlFiles.read(input);
		}
		if (!flag(yaml, "enabled", false)) {
			return new AiGatewaySettings(false, null, null);
		}
		Profile translation = profile(yaml, "translation");
		Profile moderation = profile(yaml, "ai-moderation");
		if (translation.keys().isEmpty() && moderation.keys().isEmpty()) {
			throw new IllegalArgumentException("Set at least one API key in ai-gateway.yml");
		}
		return new AiGatewaySettings(true, translation, moderation);
	}

	private static Profile profile(Map<String, Object> root, String type) {
		var settings = section(root, type);
		var provider = section(settings, "provider");
		var request = section(settings, "request");
		String base = text(provider, "base-url", "https://api.openai.com").strip();
		String target = text(provider, "endpoint", "").strip();
		URI endpoint = providerEndpoint(target.isEmpty() ? base.replaceFirst("/+$", "") + "/v1/chat/completions" : target);
		boolean openAi = "api.openai.com".equalsIgnoreCase(endpoint.getHost());
		String model = text(provider, "model", openAi ? "gpt-6-luna" : "gpt-4o-mini").strip();
		if (model.isEmpty() || model.length() > 200 || model.chars().anyMatch(Character::isISOControl)) {
			throw new IllegalArgumentException("Invalid AI gateway model");
		}
		String reasoning = text(request, "reasoning-effort", "").strip().toLowerCase(Locale.ROOT);
		if (openAi && reasoning.isEmpty() && (model.equals("gpt-6-luna") || model.startsWith("gpt-6-luna-"))) {
			reasoning = "none";
		}
		if (!Set.of("", "none", "minimal", "low", "medium", "high", "xhigh", "max").contains(reasoning)) {
			throw new IllegalArgumentException("Invalid AI gateway reasoning-effort");
		}
		Double temperature = null;
		if (flag(request, "include-temperature", false) && (!openAi || reasoning.isEmpty() || reasoning.equals("none"))) {
			Object value = request.getOrDefault("temperature", 0.2);
			if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())
					|| number.doubleValue() < 0 || number.doubleValue() > 2) {
				throw new IllegalArgumentException("Invalid AI gateway temperature");
			}
			temperature = number.doubleValue();
		}
		int timeout = integer(request, "timeout-millis", 15000, 250, 40000);
		int completionLimit = integer(request, "max-completion-tokens", 600, 1, 4096);
		int maxRetries = integer(request, "max-retries", 1, 0, 4);
		return new Profile(endpoint, model, keys(provider), timeout, completionLimit,
				openAi ? reasoning : "", temperature, maxRetries, openAi);
	}

	private static URI providerEndpoint(String address) {
		URI endpoint;
		try {
			endpoint = URI.create(address);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Invalid AI gateway provider URL");
		}
		String host = endpoint.getHost();
		boolean loopback = Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host == null ? "" : host);
		if (host == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null
				|| !("https".equalsIgnoreCase(endpoint.getScheme())
				|| loopback && "http".equalsIgnoreCase(endpoint.getScheme()))) {
			throw new IllegalArgumentException("Use HTTPS for the AI provider URL, or HTTP on loopback");
		}
		return endpoint;
	}

	private static List<String> keys(Map<String, Object> provider) {
		var keys = new LinkedHashSet<String>();
		Object list = provider.getOrDefault("api-keys", List.of());
		if (!(list instanceof List<?> values) || values.size() > 32) {
			throw new IllegalArgumentException("Invalid AI gateway api-keys list");
		}
		for (Object value : values) {
			if (!(value instanceof String key)) {
				throw new IllegalArgumentException("AI gateway keys must be strings");
			}
			addKey(keys, key);
		}
		if (keys.isEmpty()) {
			addKey(keys, text(provider, "api-key", ""));
		}
		return List.copyOf(keys);
	}

	private static void addKey(Set<String> keys, String value) {
		String key = value.strip();
		if (key.isEmpty()) {
			return;
		}
		if (key.length() > 4096 || key.chars().anyMatch(c -> c <= 32 || c >= 127)) {
			throw new IllegalArgumentException("Invalid character or length in an AI gateway key");
		}
		keys.add(key);
	}

	private static Map<String, Object> section(Map<String, Object> config, String name) {
		return config.containsKey(name) ? YamlFiles.mapping(config.get(name), name) : Map.of();
	}

	private static boolean flag(Map<String, Object> config, String name, boolean fallback) {
		if (config.getOrDefault(name, fallback) instanceof Boolean value) {
			return value;
		}
		throw new IllegalArgumentException("Expected an AI gateway boolean: " + name);
	}

	private static String text(Map<String, Object> config, String name, String fallback) {
		if (config.getOrDefault(name, fallback) instanceof String value) {
			return value;
		}
		throw new IllegalArgumentException("Expected an AI gateway string: " + name);
	}

	private static int integer(Map<String, Object> config, String name, int fallback, int min, int max) {
		if (config.getOrDefault(name, fallback) instanceof Integer value && value >= min && value <= max) {
			return value;
		}
		throw new IllegalArgumentException("Invalid AI gateway integer: " + name);
	}

	public record Profile(URI endpoint, String model, List<String> keys, int timeoutMillis, int completionLimit,
						  String reasoning, Double temperature, int maxRetries, boolean openAi) {}
}
