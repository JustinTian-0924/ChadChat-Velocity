package basementhost.randomchad.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public record AiGatewayRequest(Kind kind, String systemPrompt, String userPrompt) {
	static final int MAX_PAYLOAD = 200_000;
	public static final int REQUEST_TIMEOUT_MILLIS = 45_000;
	public static final int MAX_RESULT = 32_768;

	public AiGatewayRequest {
		if (kind == null || systemPrompt == null || userPrompt == null) {
			throw new IllegalArgumentException("Invalid AI gateway request");
		}
	}

	public JsonArray messages() {
		JsonArray messages = new JsonArray();
		messages.add(message("system", systemPrompt));
		messages.add(message("user", userPrompt));
		return messages;
	}

	String encode() {
		checkGatewaySize();
		JsonObject payload = new JsonObject();
		payload.addProperty("kind", kind.name());
		payload.addProperty("systemPrompt", systemPrompt);
		payload.addProperty("userPrompt", userPrompt);
		return payload.toString();
	}

	public static AiGatewayRequest decode(String payload) {
		if (payload == null || payload.length() > MAX_PAYLOAD) {
			throw new IllegalArgumentException("Invalid AI gateway payload");
		}
		JsonObject json = JsonParser.parseString(payload).getAsJsonObject();
		AiGatewayRequest request = new AiGatewayRequest(Kind.valueOf(json.get("kind").getAsString()),
				json.get("systemPrompt").getAsString(), json.get("userPrompt").getAsString());
		request.checkGatewaySize();
		return request;
	}

	private void checkGatewaySize() {
		if (systemPrompt.isBlank() || userPrompt.isBlank() || systemPrompt.length() + (long) userPrompt.length() > 32_768) {
			throw new IllegalArgumentException("Invalid AI gateway prompt size");
		}
	}

	private static JsonObject message(String role, String content) {
		JsonObject message = new JsonObject();
		message.addProperty("role", role);
		message.addProperty("content", content);
		return message;
	}

	public enum Kind {
		TRANSLATION, MODERATION
	}
}
