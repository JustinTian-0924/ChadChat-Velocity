package basementhost.randomchad.velocity;

import basementhost.randomchad.velocity.command.ConfigCommand;
import basementhost.randomchad.velocity.service.PublisherService;
import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

import java.nio.file.Path;

public final class ChadChatVelocity {
	private final ProxyServer proxy;
	private final PublisherService service;

	@Inject
	public ChadChatVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
		this.proxy = proxy;
		this.service = new PublisherService(dataDirectory, logger);
	}

	@Subscribe
	public void initialize(ProxyInitializeEvent event) {
		service.start();
		var commands = proxy.getCommandManager();
		var metadata = commands.metaBuilder("chadchatvelocity").aliases("ccv").plugin(this).build();
		commands.register(metadata, new ConfigCommand(service));
	}

	@Subscribe
	public void shutdown(ProxyShutdownEvent event) {
		service.close();
	}
}
