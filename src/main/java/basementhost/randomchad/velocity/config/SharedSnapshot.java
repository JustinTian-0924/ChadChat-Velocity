package basementhost.randomchad.velocity.config;

import basementhost.randomchad.storage.ManagedConfig;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

// Version 1 follows the allowlist and field rules of ChadChat's Paper SharedConfig.
public final class SharedSnapshot {
	private static final int MAX_PAYLOAD = 262_144;
	private static final List<String> SECTIONS = List.of(
			"chat", "chat-limits", "tracked-commands", "moderation", "staff-review", "ignore-system"
	);
	private static final List<String> TRANSLATION = List.of("default-language", "supported-languages", "quota");
	private final Map<String, Object> defaults = new LinkedHashMap<>();

	public SharedSnapshot(InputStream paperDefaults) throws IOException {
		var paper = YamlFiles.read(paperDefaults);
		SECTIONS.forEach(key -> defaults.put(key, paper.get(key)));
		var sourceTranslation = YamlFiles.mapping(paper.get("translation"), "translation");
		Map<String, Object> translation = new LinkedHashMap<>();
		TRANSLATION.forEach(key -> translation.put(key, sourceTranslation.get(key)));
		defaults.put("translation", translation);
	}

	public Publication prepare(Map<String, Object> draft) {
		Map<String, Object> base = new LinkedHashMap<>(draft);
		String managed = base.containsKey("managed") ? ManagedConfig.encodeDraft(base.remove("managed")) : null;
		return new Publication(capture(base), managed);
	}

	public record Publication(String payload, String managedPayload) {}

	public String capture(Map<String, Object> draft) {
		var snapshot = readSection("", draft, defaults, false);
		validateLanguages(snapshot);
		String payload = YamlFiles.dump(snapshot);
		checkSize(payload);
		return payload;
	}

	public void validate(String payload) {
		checkSize(payload);
		var snapshot = readSection("", YamlFiles.parse(payload), defaults, true);
		validateLanguages(snapshot);
	}

	private static Map<String, Object> readSection(String path, Map<String, Object> supplied,
												   Map<String, Object> template, boolean complete) {
		Map<String, Object> result = new LinkedHashMap<>();
		String prefix = path.isEmpty() ? "" : path + ".";
		if (path.equals("translation.quota.groups") || path.equals("tracked-commands.content-start-index")) {
			require(supplied.size() <= 128, path);
			Object sample = path.equals("translation.quota.groups") ? template.get("default") : 0;
			supplied.forEach((key, value) -> {
				require(key.matches("[A-Za-z0-9_:-]{1,64}"), path);
				result.put(key, read(prefix + key, value, sample, complete));
			});
		} else {
			for (String key : supplied.keySet()) {
				require(template.containsKey(key), "unknown field " + prefix + key);
			}
			template.forEach((key, sample) -> {
				Object value = supplied.containsKey(key) ? supplied.get(key) : complete ? null : sample;
				result.put(key, read(prefix + key, value, sample, complete));
			});
		}
		return result;
	}

	private static Object read(String path, Object value, Object template, boolean complete) {
		if (template instanceof Map<?, ?>) {
			return readSection(path, YamlFiles.mapping(value, path), YamlFiles.mapping(template, path), complete);
		}
		if (template instanceof List<?>) {
			require(value instanceof List<?> list && list.size() <= 128, path);
			return readList(path, (List<?>) value);
		}
		if (template instanceof Integer) {
			if (path.endsWith(".priority")) {
				return integer(value, -1_000_000, 1_000_000, path);
			}
			int minimum = path.endsWith("-seconds") || path.endsWith(".amount") && path.contains("strike-decay") ? 1 : 0;
			int maximum = path.endsWith("-seconds") ? 31_536_000 : 1_000_000_000;
			return integer(value, minimum, maximum, path);
		}
		if (template instanceof String) {
			String text = string(value, path);
			switch (path) {
				case "chat.format" -> require(text.contains("{message}"), path);
				case "translation.default-language" -> require(text.matches("[A-Za-z0-9_-]{1,35}"), path);
				case "moderation.auto-mute.strike-after-mute.mode" ->
						require(Set.of("reset", "set", "keep").contains(text.toLowerCase(Locale.ROOT)), path);
				case "ignore-system.blocked-message-display.mode" ->
						require(Set.of("hidden", "placeholder").contains(text.toLowerCase(Locale.ROOT)), path);
				default -> { }
			}
			return text;
		}
		require(template instanceof Boolean && value instanceof Boolean, path);
		return value;
	}

	private static List<?> readList(String path, List<?> items) {
		return switch (path) {
			case "chat.group-formats.formats" -> items.stream().map(item -> {
				var entry = YamlFiles.mapping(item, path);
				require(Set.of("permission", "format").containsAll(entry.keySet()), path);
				String permission = string(entry.get("permission"), path + ".permission");
				String format = string(entry.get("format"), path + ".format");
				require(!permission.isBlank() && format.contains("{message}"), path);
				return new LinkedHashMap<>(Map.of("permission", permission, "format", format));
			}).toList();
			case "moderation.auto-mute.stages" -> {
				Set<Integer> thresholds = new HashSet<>();
				yield items.stream().map(item -> {
					var entry = YamlFiles.mapping(item, path);
					require(Set.of("threshold", "duration-seconds", "reason").containsAll(entry.keySet()), path);
					int threshold = integer(entry.get("threshold"), 1, 1_000_000, path + ".threshold");
					int duration = integer(entry.get("duration-seconds"), 1, 31_536_000, path + ".duration-seconds");
					require(thresholds.add(threshold), path + " duplicate threshold");
					Map<String, Object> stage = new LinkedHashMap<>();
					stage.put("threshold", threshold);
					stage.put("duration-seconds", duration);
					if (entry.containsKey("reason")) {
						stage.put("reason", string(entry.get("reason"), path + ".reason"));
					}
					return stage;
				}).toList();
			}
			case "tracked-commands.list", "translation.supported-languages" -> items.stream().map(item -> {
				String text = string(item, path);
				require(text.matches("[A-Za-z0-9_:-]{1,64}"), path);
				return text;
			}).toList();
			default -> throw new IllegalArgumentException("Unknown shared list " + path);
		};
	}

	private static void validateLanguages(Map<String, Object> snapshot) {
		var translation = YamlFiles.mapping(snapshot.get("translation"), "translation");
		String preferred = (String) translation.get("default-language");
		var supported = (List<?>) translation.get("supported-languages");
		require(supported.stream().anyMatch(code -> preferred.equalsIgnoreCase((String) code)),
				"translation.default-language must appear in translation.supported-languages");
	}

	private static String string(Object value, String path) {
		require(value instanceof String text && text.length() <= 4096, path);
		return (String) value;
	}

	private static int integer(Object value, int min, int max, String path) {
		require(value instanceof Integer number && number >= min && number <= max, path);
		return (Integer) value;
	}

	private static void checkSize(String payload) {
		require(payload != null && payload.length() <= MAX_PAYLOAD, "snapshot size");
	}

	private static void require(boolean condition, String path) {
		if (!condition) {
			throw new IllegalArgumentException("Invalid shared configuration: " + path);
		}
	}
}
