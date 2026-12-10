package basementhost.randomchad.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

// This extension travels alongside the original Paper configuration snapshot.
public record ManagedConfig(Map<String, Object> settings, List<WordList> wordLists) {
	private static final int MAX_PAYLOAD = 262_144;
	private static final Gson JSON = new GsonBuilder().serializeNulls().create();
	private static final ManagedConfig EMPTY = new ManagedConfig(Map.of(), null);
	private static final Map<String, Kind> FIELDS = Map.ofEntries(
			Map.entry("cross-server-chat.format", Kind.CHAT_FORMAT),
			Map.entry("ai-gateway.enabled", Kind.BOOLEAN),
			Map.entry("translation.enabled", Kind.BOOLEAN),
			Map.entry("translation.max-length", Kind.MESSAGE_LENGTH),
			Map.entry("translation.button.text", Kind.TEXT),
			Map.entry("translation.provider.model", Kind.MODEL),
			Map.entry("ai-moderation.enabled", Kind.BOOLEAN),
			Map.entry("ai-moderation.mode", Kind.MODERATION_MODE),
			Map.entry("ai-moderation.trigger.review-safe-messages", Kind.BOOLEAN),
			Map.entry("ai-moderation.trigger.min-local-score", Kind.SCORE),
			Map.entry("ai-moderation.fallback.on-error", Kind.FALLBACK),
			Map.entry("ai-moderation.provider.model", Kind.MODEL)
	);

	public ManagedConfig {
		settings = Map.copyOf(settings);
		wordLists = wordLists == null ? null : List.copyOf(wordLists);
	}

	public static String encodeDraft(Object draft) {
		require(draft instanceof Map<?, ?>, "managed");
		try {
			var json = JSON.toJsonTree(draft);
			String payload = json.toString();
			decode(payload);
			return json.getAsJsonObject().size() == 0 ? null : payload;
		} catch (IllegalStateException | StackOverflowError e) {
			throw new IllegalArgumentException("Invalid managed configuration");
		}
	}

	public static ManagedConfig decode(String payload) {
		if (payload == null) {
			return EMPTY;
		}
		require(payload.length() <= MAX_PAYLOAD, "snapshot size");
		try {
			JsonElement root = JsonParser.parseString(payload);
			require(root.isJsonObject(), "managed");
			var object = root.getAsJsonObject();
			List<WordList> words = object.has("wordlists") ? parseWordLists(object.remove("wordlists")) : null;
			Map<String, Object> settings = new LinkedHashMap<>();
			flatten(object, "", settings);
			return new ManagedConfig(settings, words);
		} catch (JsonParseException e) {
			throw new IllegalArgumentException("Invalid managed configuration payload");
		}
	}

	private static void flatten(JsonElement input, String path, Map<String, Object> result) {
		Kind kind = FIELDS.get(path);
		if (kind != null) {
			result.put(path, field(input, path, kind));
		} else {
			require(input.isJsonObject() && (path.isEmpty()
					|| FIELDS.keySet().stream().anyMatch(key -> key.startsWith(path + "."))), path);
			for (var entry : input.getAsJsonObject().entrySet()) {
				String key = entry.getKey();
				require(key.matches("[a-z][a-z-]*"), path);
				flatten(entry.getValue(), path.isEmpty() ? key : path + "." + key, result);
			}
		}
	}

	private static Object field(JsonElement value, String path, Kind kind) {
		return switch (kind) {
			case BOOLEAN -> {
				require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean(), path);
				yield value.getAsBoolean();
			}
			case SCORE -> integer(value, path, 0, 100);
			case MESSAGE_LENGTH -> integer(value, path, 1, 65536);
			case CHAT_FORMAT -> {
				String text = text(value, path, 4096);
				require(text.contains("{message}"), path);
				yield text;
			}
			case TEXT -> text(value, path, 4096);
			case MODEL -> {
				String text = text(value, path, 200).strip();
				require(!text.isEmpty() && text.chars().noneMatch(Character::isISOControl), path);
				yield text;
			}
			case MODERATION_MODE -> choice(value, path, Set.of("LOCAL_ONLY", "LOCAL_THEN_AI", "AI_ALL"));
			case FALLBACK -> choice(value, path, Set.of("ALLOW", "BLOCK", "LOCAL"));
		};
	}

	private static List<WordList> parseWordLists(JsonElement input) {
		require(input.isJsonArray() && input.getAsJsonArray().size() <= 64, "wordlists");
		List<WordList> result = new ArrayList<>();
		int total = 0;
		for (JsonElement item : input.getAsJsonArray()) {
			require(item.isJsonObject(), "wordlists");
			var entry = item.getAsJsonObject();
			require(Set.of("category", "language", "words").containsAll(entry.keySet()), "wordlists");
			String category = choice(entry.get("category"), "wordlists.category",
					Set.of("PROFANITY", "ADVERTISEMENT", "POLITICS"));
			String language = entry.has("language")
					? text(entry.get("language"), "wordlists.language", 32).strip().toLowerCase(Locale.ROOT)
					: "generic";
			require(language.matches("[a-z0-9_-]{1,32}"), "wordlists.language");
			JsonElement words = entry.get("words");
			require(words != null && words.isJsonArray(), "wordlists.words");
			total += words.getAsJsonArray().size();
			require(total <= 10_000, "wordlists.words");
			List<String> validated = new ArrayList<>();
			for (JsonElement word : words.getAsJsonArray()) {
				String value = text(word, "wordlists.words", 200).strip();
				require(!value.isEmpty(), "wordlists.words");
				validated.add(value);
			}
			result.add(new WordList(category, language, validated));
		}
		return result;
	}

	private static String choice(JsonElement value, String path, Set<String> allowed) {
		String result = text(value, path, 32).strip().toUpperCase(Locale.ROOT);
		require(allowed.contains(result), path);
		return result;
	}

	private static int integer(JsonElement value, String path, int minimum, int maximum) {
		require(value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber(), path);
		try {
			int number = value.getAsBigDecimal().intValueExact();
			require(number >= minimum && number <= maximum, path);
			return number;
		} catch (ArithmeticException e) {
			throw new IllegalArgumentException("Invalid managed configuration: " + path);
		}
	}

	private static String text(JsonElement value, String path, int limit) {
		require(value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
				&& value.getAsString().length() <= limit, path);
		return value.getAsString();
	}

	private static void require(boolean valid, String path) {
		if (!valid) {
			throw new IllegalArgumentException("Invalid managed configuration: " + path);
		}
	}

	private enum Kind {
		BOOLEAN, SCORE, MESSAGE_LENGTH, CHAT_FORMAT, TEXT, MODEL, MODERATION_MODE, FALLBACK
	}

	public record WordList(String category, String language, List<String> words) {
		public WordList {
			words = List.copyOf(words);
		}
	}
}
