package basementhost.randomchad.velocity.service;

import basementhost.randomchad.storage.AiGatewayRequest;
import basementhost.randomchad.velocity.config.AiGatewaySettings;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class AiProviderClient {
	private final AiGatewaySettings.Profile profile;
	private final AtomicInteger cursor = new AtomicInteger();

	public AiProviderClient(AiGatewaySettings.Profile profile) {
		this.profile = profile;
	}

	public String complete(AiGatewayRequest request, long remainingMillis) {
		int keyCount = profile.keys().size();
		if (keyCount == 0 || remainingMillis <= 250) {
			return null;
		}
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(remainingMillis - 200);
		int start = Math.floorMod(cursor.getAndIncrement(), keyCount);
		int attempts = Math.min(keyCount, profile.maxRetries() + 1);
		byte[] payload = body(request).toString().getBytes(StandardCharsets.UTF_8);
		for (int i = 0; i < attempts && !Thread.currentThread().isInterrupted(); i++) {
			long timeLeft = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
			if (timeLeft < 50) {
				break;
			}
			String key = profile.keys().get((start + i) % keyCount);
			try {
				return send(key, payload, (int) Math.min(timeLeft, profile.timeoutMillis()));
			} catch (UpstreamError e) {
				if (!e.retryable()) {
					break;
				}
			} catch (IOException e) {
				// Try the next configured key while this request is still live.
			} catch (RuntimeException e) {
				// A malformed response is a failed request, regardless of its HTTP status.
				break;
			}
		}
		return null;
	}

	private JsonObject body(AiGatewayRequest request) {
		JsonObject body = new JsonObject();
		body.addProperty("model", profile.model());
		body.add("messages", request.messages());
		if (profile.openAi()) {
			body.addProperty("max_completion_tokens", profile.completionLimit());
			if (!profile.reasoning().isEmpty()) {
				body.addProperty("reasoning_effort", profile.reasoning());
			}
		} else if (request.kind() == AiGatewayRequest.Kind.TRANSLATION) {
			body.addProperty("max_tokens", profile.completionLimit());
		}
		if (profile.temperature() != null) {
			body.addProperty("temperature", profile.temperature());
		}
		return body;
	}

	private String send(String key, byte[] payload, int timeout) throws IOException {
		var connection = (HttpURLConnection) profile.endpoint().toURL().openConnection();
		try {
			connection.setInstanceFollowRedirects(false);
			connection.setRequestMethod("POST");
			connection.setRequestProperty("Authorization", "Bearer " + key);
			connection.setRequestProperty("Content-Type", "application/json");
			connection.setConnectTimeout(timeout);
			connection.setReadTimeout(timeout);
			connection.setDoOutput(true);
			connection.setFixedLengthStreamingMode(payload.length);
			try (var output = connection.getOutputStream()) {
				output.write(payload);
			}
			int status = connection.getResponseCode();
			if (status < 200 || status >= 300) {
				throw new UpstreamError(status);
			}
			try (var input = connection.getInputStream()) {
				byte[] bytes = input.readNBytes(1_048_577);
				if (bytes.length > 1_048_576) {
					return null;
				}
				var response = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
				var content = response.getAsJsonArray("choices").get(0).getAsJsonObject()
						.getAsJsonObject("message").get("content");
				if (content == null || !content.isJsonPrimitive() || !content.getAsJsonPrimitive().isString()) {
					return null;
				}
				String result = content.getAsString();
				return result.isBlank() || result.length() > AiGatewayRequest.MAX_RESULT
						|| profile.keys().stream().anyMatch(result::contains) ? null : result;
			}
		} finally {
			connection.disconnect();
		}
	}

	private static final class UpstreamError extends IOException {
		private final int status;

		UpstreamError(int status) {
			this.status = status;
		}

		boolean retryable() {
			return status == 401 || status == 403 || status == 408 || status == 429 || status >= 500;
		}
	}
}
