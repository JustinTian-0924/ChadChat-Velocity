package basementhost.randomchad.velocity.command;

import basementhost.randomchad.velocity.service.PublisherService;
import basementhost.randomchad.velocity.service.PublisherService.Action;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import net.kyori.adventure.text.Component;

import java.util.List;
import java.util.Locale;

public final class ConfigCommand implements SimpleCommand {
	private static final String ADMIN = "chadchatvelocity.admin";
	private static final List<String> SUBCOMMANDS = List.of("status", "validate", "publish", "rollback");
	private final PublisherService service;

	public ConfigCommand(PublisherService service) {
		this.service = service;
	}

	@Override
	public boolean hasPermission(Invocation invocation) {
		return invocation.source() instanceof ConsoleCommandSource || invocation.source().hasPermission(ADMIN);
	}

	@Override
	public void execute(Invocation invocation) {
		if (!hasPermission(invocation)) {
			return;
		}
		String[] args = invocation.arguments();
		Action action = parseAction(args);
		long version = 0;
		if (action == Action.ROLLBACK && args.length == 2) {
			try {
				version = Long.parseLong(args[1]);
			} catch (NumberFormatException ignored) {
				// The help text below describes the expected argument.
			}
		}
		if (action == null || (action == Action.ROLLBACK ? version <= 0 : args.length > 1)) {
			invocation.source().sendMessage(Component.text(service.message("usage")));
			return;
		}
		var sender = invocation.source();
		service.execute(action, version, result -> sender.sendMessage(Component.text(result)));
	}

	private static Action parseAction(String[] args) {
		if (args.length == 0) {
			return Action.STATUS;
		}
		return switch (args[0].toLowerCase(Locale.ROOT)) {
			case "status" -> Action.STATUS;
			case "validate" -> Action.VALIDATE;
			case "publish" -> Action.PUBLISH;
			case "rollback" -> Action.ROLLBACK;
			default -> null;
		};
	}

	@Override
	public List<String> suggest(Invocation invocation) {
		String[] args = invocation.arguments();
		if (!hasPermission(invocation) || args.length > 1) {
			return List.of();
		}
		String prefix = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
		return SUBCOMMANDS.stream().filter(command -> command.startsWith(prefix)).toList();
	}
}
