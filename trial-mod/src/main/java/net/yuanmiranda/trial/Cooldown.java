package net.yuanmiranda.trial;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** A real time or game time cooldown that a command sets, saved in the config folder. */
public class Cooldown {
	private static final Pattern TIME = Pattern.compile("(\\d{1,4})([smhd])");
	private static final long MAX_MILLIS = 7L * 24 * 60 * 60 * 1000;

	private final String command, title;
	private final Path file;
	private final long minMillis;
	private final List<String> presets;
	private String key;
	private long millis;

	Cooldown(String command, String file, String title, String fallback, long minMillis, List<String> presets) {
		this.command = command;
		this.title = title;
		this.file = FabricLoader.getInstance().getConfigDir().resolve(file);
		this.minMillis = minMillis;
		this.presets = presets;
		key = fallback;
		millis = parse(fallback);
	}

	public long millis() {
		return millis;
	}

	/** "off", or a number followed by s, m, h or d. -1 if it is not allowed. */
	private long parse(String text) {
		long value = 0;
		if (!text.equals("off")) {
			var match = TIME.matcher(text);
			if (!match.matches()) return -1;
			long unit = switch (match.group(2)) {
				case "s" -> 1000L;
				case "m" -> 60_000L;
				case "h" -> 3_600_000L;
				default -> 86_400_000L;
			};
			value = Long.parseLong(match.group(1)) * unit;
		}
		return value < minMillis || value > MAX_MILLIS ? -1 : value;
	}

	void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal(command)
				.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				.executes(c -> {
					c.getSource().sendSuccess(() -> Component.literal(title + ": " + key), false);
					return 1;
				})
				.then(Commands.argument("time", StringArgumentType.word())
						.suggests((c, b) -> SharedSuggestionProvider.suggest(presets, b))
						.executes(c -> set(c.getSource(), StringArgumentType.getString(c, "time").toLowerCase(Locale.ROOT)))));
	}

	private int set(CommandSourceStack source, String text) {
		long value = parse(text);
		if (value < 0) {
			source.sendFailure(Component.literal("Use a time like " + String.join(", ", presets) + " (at most 7d)."));
			return 0;
		}
		key = text;
		millis = value;
		try {
			Files.writeString(file, text);
		} catch (IOException e) {
			source.sendFailure(Component.literal("Could not save it, so a restart will undo this: " + e.getMessage()));
		}
		source.sendSuccess(() -> Component.literal(title + ": " + text), true);
		return 1;
	}

	void load() {
		try {
			if (!Files.exists(file)) return;
			String text = Files.readString(file).trim();
			long value = parse(text);
			if (value >= 0) {
				key = text;
				millis = value;
			}
		} catch (IOException e) {
			// keep the default
		}
	}
}
