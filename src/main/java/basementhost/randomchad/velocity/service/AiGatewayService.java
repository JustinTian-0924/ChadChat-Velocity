package basementhost.randomchad.velocity.service;

import basementhost.randomchad.storage.AiGatewayRequest;
import basementhost.randomchad.storage.AiGatewayStore;
import basementhost.randomchad.velocity.config.AiGatewaySettings;
import org.slf4j.Logger;

import java.sql.SQLException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public final class AiGatewayService implements AutoCloseable {
	private final AiGatewayStore store;
	private final AiProviderClient translation;
	private final AiProviderClient moderation;
	private final Logger logger;
	private final ScheduledExecutorService dispatcher = Executors.newSingleThreadScheduledExecutor(task ->
			Thread.ofPlatform().name("ChadChatVelocity-ai-dispatcher").daemon().unstarted(task));
	private final ExecutorService requests = Executors.newFixedThreadPool(4, task ->
			Thread.ofPlatform().name("ChadChatVelocity-ai-request").daemon().unstarted(task));
	private final Semaphore slots = new Semaphore(4);
	private volatile boolean active;
	private long lastPrune;
	private boolean databaseUnavailable;

	public AiGatewayService(AiGatewayStore store, AiGatewaySettings settings, Logger logger) {
		this.store = store;
		this.logger = logger;
		this.translation = new AiProviderClient(settings.translation());
		this.moderation = new AiProviderClient(settings.moderation());
	}

	public void start() {
		dispatcher.scheduleWithFixedDelay(this::dispatch, 0, 200, TimeUnit.MILLISECONDS);
	}

	public void setActive(boolean active) {
		this.active = active;
	}

	private void dispatch() {
		if (!active) {
			return;
		}
		try {
			long now = System.nanoTime();
			if (lastPrune == 0 || now - lastPrune >= TimeUnit.SECONDS.toNanos(15)) {
				store.pruneExpired();
				lastPrune = now;
			}
			while (active && slots.tryAcquire()) {
				boolean submitted = false;
				try {
					var job = store.claim();
					if (job == null) {
						break;
					}
					requests.execute(() -> process(job));
					submitted = true;
				} finally {
					if (!submitted) {
						slots.release();
					}
				}
			}
			databaseUnavailable = false;
		} catch (SQLException e) {
			if (!databaseUnavailable && !dispatcher.isShutdown()) {
				logger.warn("ChadChatVelocity AI queue is unavailable (SQL state {}).", e.getSQLState());
				databaseUnavailable = true;
			}
		} catch (RejectedExecutionException ignored) {
			// The proxy is stopping while this dispatcher finishes its last iteration.
		}
	}

	private void process(AiGatewayStore.Job job) {
		try {
			String result = null;
			if (active && !requests.isShutdown()) {
				try {
					var request = AiGatewayRequest.decode(job.payload());
					var client = request.kind() == AiGatewayRequest.Kind.TRANSLATION ? translation : moderation;
					result = client.complete(request, job.remainingMillis());
				} catch (RuntimeException ignored) {
					// Return a failure without sending provider details or the request body to Paper.
				}
			}
			store.finish(job, result);
		} catch (SQLException e) {
			if (!requests.isShutdown()) {
				logger.debug("ChadChatVelocity could not save an AI result (SQL state {}).", e.getSQLState());
			}
		} finally {
			slots.release();
		}
	}

	@Override
	public void close() {
		active = false;
		dispatcher.shutdownNow();
		requests.shutdownNow();
	}
}
