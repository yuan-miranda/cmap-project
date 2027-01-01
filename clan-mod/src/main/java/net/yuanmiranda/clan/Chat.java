package net.yuanmiranda.clan;

import com.google.gson.Gson;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * /focus all|discord|mention|discord+mention picks what chat a player sees, /mute hides one person from them,
 * and /timeout (operators) stops someone from talking for a while. Saved in the world's chat.json.
 */
public final class Chat {
	private static final Logger LOGGER = LoggerFactory.getLogger("clans");
	private static final Gson GSON = new Gson();
	private static final Set<String> TALK_COMMANDS = Set.of("msg", "tell", "w", "me", "say", "teammsg", "tm", "cc");
	private static final Pattern DURATION = Pattern.compile("(\\d{1,5})([smhd])");

	private static final class Saved {
		Map<String, String> modes = new HashMap<>();       // player id -> "discord", "mention" or "discord+mention"
		Map<String, Set<String>> muted = new HashMap<>();  // player id -> names they muted
		Map<String, Long> timeouts = new HashMap<>();      // name -> when it ends, in milliseconds
	}

	private static Saved data = new Saved();
	private static Path file;

	private Chat() {}

	// ---- what a player sees ----

	/** Public chat from another player. */
	public static boolean hides(ServerPlayer viewer, OutgoingChatMessage message, ChatType.Bound type) {
		String sender = senderName(viewer, message);
		// private messages have their own chat types; only a mute hides those
		if (sender != null && isMuted(viewer, sender)) return true;
		if (!type.chatType().is(ChatType.CHAT) || viewer.getScoreboardName().equalsIgnoreCase(sender)) return false;
		String mode = data.modes.get(viewer.getStringUUID());
		if (mode == null) return false;
		return mode.equals("discord") || !Mentions.names(message.content().getString(), viewer.getScoreboardName());
	}

	/** System messages: Discord chat from the bridge, joins, deaths, advancements and tips. */
	public static boolean hidesSystem(ServerPlayer viewer, Component message) {
		String text = message.getString();
		boolean discord = text.startsWith("[Discord] ") || text.startsWith("    ┌") || text.startsWith("    └");
		if (discord) {
			Matcher line = Pattern.compile("<([^>]*)> ?(.*)", Pattern.DOTALL).matcher(text);
			boolean said = line.find();
			if (said && isMuted(viewer, line.group(1))) return true;
			return "mention".equals(data.modes.get(viewer.getStringUUID()))
					&& !Mentions.names(said ? line.group(2) : text, viewer.getScoreboardName());
		}
		if (!data.modes.containsKey(viewer.getStringUUID())) return false;
		return text.startsWith("[Tip] ") || announcement(message);
	}

	private static boolean announcement(Component message) {
		if (message.getContents() instanceof TranslatableContents translated) {
			String key = translated.getKey();
			if (key.startsWith("multiplayer.player.") || key.startsWith("death.") || key.startsWith("chat.type.advancement.")) return true;
			for (Object arg : translated.getArgs()) if (arg instanceof Component part && announcement(part)) return true;
		}
		return message.getSiblings().stream().anyMatch(Chat::announcement);
	}

	private static String senderName(ServerPlayer viewer, OutgoingChatMessage message) {
		if (!(message instanceof OutgoingChatMessage.Player signed)) return null;
		ServerPlayer sender = viewer.level().getServer().getPlayerList().getPlayer(signed.message().sender());
		return sender == null ? null : sender.getScoreboardName();
	}

	static boolean isMuted(ServerPlayer viewer, String name) {
		return data.muted.getOrDefault(viewer.getStringUUID(), Set.of()).contains(name.toLowerCase(Locale.ROOT));
	}

	// ---- timeouts ----

	/** Tells the player and returns true when they are timed out. */
	public static boolean silenced(ServerPlayer player) {
		if (Lock.isLocked(player)) {
			Lock.remind(player);
			return true;
		}
		String name = player.getScoreboardName().toLowerCase(Locale.ROOT);
		Long until = data.timeouts.get(name);
		if (until == null) return false;
		long left = until - System.currentTimeMillis();
		if (left <= 0) {
			data.timeouts.remove(name);
			save();
			return false;
		}
		player.sendSystemMessage(Component.literal("You are timed out for another " + span(left) + ".").withStyle(ChatFormatting.RED));
		return true;
	}

	/** Whether a typed command is one that talks to other players, from someone timed out. */
	public static boolean silencedCommand(ServerPlayer player, String command) {
		if (Lock.isLocked(player)) {
			if (Lock.allows(command)) return false;
			Lock.remind(player);
			return true;
		}
		String[] words = command.trim().split("\\s+");
		boolean talks = words.length > 1 && (TALK_COMMANDS.contains(words[0].replace("minecraft:", ""))
				|| words.length > 2 && words[0].equals("clan") && words[1].equals("chat"));
		return talks && silenced(player);
	}

	private static String span(long millis) {
		long s = Math.max(1, (millis + 999) / 1000);
		if (s < 60) return s + "s";
		if (s < 3600) return (s + 59) / 60 + "m";
		if (s < 86400) return s / 3600 + "h " + s % 3600 / 60 + "m";
		return s / 86400 + "d " + s % 86400 / 3600 + "h";
	}

	// ---- commands ----

	static void register() {
		ServerLifecycleEvents.SERVER_STARTING.register(Chat::load);
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
			var focus = Commands.literal("focus").executes(c -> {
				ServerPlayer player = c.getSource().getPlayerOrException();
				return setMode(player, data.modes.containsKey(player.getStringUUID()) ? "all" : "mention");
			});
			for (String mode : List.of("all", "discord", "mention", "discord+mention")) {
				focus.then(Commands.literal(mode).executes(c -> setMode(c.getSource().getPlayerOrException(), mode)));
			}
			dispatcher.register(focus);

			dispatcher.register(Commands.literal("mute")
					.executes(c -> {
						ServerPlayer player = c.getSource().getPlayerOrException();
						Set<String> names = data.muted.getOrDefault(player.getStringUUID(), Set.of());
						reply(c.getSource(), names.isEmpty() ? "You have nobody muted." : "Muted: " + String.join(", ", names));
						return 1;
					})
					.then(name().executes(c -> {
						ServerPlayer player = c.getSource().getPlayerOrException();
						String target = resolve(c.getSource().getServer(), StringArgumentType.getString(c, "name"));
						if (target.equalsIgnoreCase(player.getScoreboardName())) {
							c.getSource().sendFailure(Component.literal("You cannot mute yourself."));
							return 0;
						}
						data.muted.computeIfAbsent(player.getStringUUID(), k -> new HashSet<>()).add(target.toLowerCase(Locale.ROOT));
						save();
						reply(c.getSource(), "Muted " + target + ". /unmute " + target + " undoes it.");
						return 1;
					})));
			dispatcher.register(Commands.literal("unmute")
					.then(name().executes(c -> {
						ServerPlayer player = c.getSource().getPlayerOrException();
						String target = resolve(c.getSource().getServer(), StringArgumentType.getString(c, "name"));
						Set<String> names = data.muted.get(player.getStringUUID());
						if (names == null || !names.remove(target.toLowerCase(Locale.ROOT))) {
							c.getSource().sendFailure(Component.literal(target + " is not muted."));
							return 0;
						}
						save();
						reply(c.getSource(), "Unmuted " + target + ".");
						return 1;
					})));

			dispatcher.register(Commands.literal("timeout")
					.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
					.executes(c -> {
						long now = System.currentTimeMillis();
						List<String> running = new ArrayList<>();
						data.timeouts.forEach((n, until) -> { if (until > now) running.add(n + " (" + span(until - now) + ")"); });
						reply(c.getSource(), running.isEmpty() ? "Nobody is timed out." : "Timed out: " + String.join(", ", running));
						return 1;
					})
					.then(name()
							.then(Commands.literal("remove").executes(c -> {
								String target = resolve(c.getSource().getServer(), StringArgumentType.getString(c, "name"));
								if (data.timeouts.remove(target.toLowerCase(Locale.ROOT)) == null) {
									c.getSource().sendFailure(Component.literal(target + " is not timed out."));
									return 0;
								}
								save();
								tell(c.getSource().getServer(), target, "Your timeout was removed.");
								reply(c.getSource(), "Removed the timeout on " + target + ".");
								return 1;
							}))
							.then(Commands.argument("time", StringArgumentType.word())
									.suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("5m", "30m", "1h", "1d", "remove"), b))
									.executes(c -> {
										Matcher time = DURATION.matcher(StringArgumentType.getString(c, "time").toLowerCase(Locale.ROOT));
										if (!time.matches()) {
											c.getSource().sendFailure(Component.literal("Use a time like 30s, 10m, 2h or 1d."));
											return 0;
										}
										long millis = Long.parseLong(time.group(1)) * 1000 * switch (time.group(2)) {
											case "s" -> 1;
											case "m" -> 60;
											case "h" -> 3600;
											default -> 86400;
										};
										String target = resolve(c.getSource().getServer(), StringArgumentType.getString(c, "name"));
										data.timeouts.put(target.toLowerCase(Locale.ROOT), System.currentTimeMillis() + millis);
										save();
										tell(c.getSource().getServer(), target, "You were timed out from chat for " + span(millis) + ".");
										reply(c.getSource(), "Timed out " + target + " for " + span(millis) + ".");
										return 1;
									}))));
		});
	}

	private static com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, String> name() {
		return Commands.argument("name", StringArgumentType.word())
				.suggests((c, b) -> SharedSuggestionProvider.suggest(c.getSource().getOnlinePlayerNames(), b));
	}

	/** The online player's real name, also found without the dot Bedrock names start with. */
	static String resolve(MinecraftServer server, String typed) {
		List<ServerPlayer> online = server.getPlayerList().getPlayers();
		for (ServerPlayer p : online) if (p.getScoreboardName().equalsIgnoreCase(typed)) return p.getScoreboardName();
		for (ServerPlayer p : online) if (p.getScoreboardName().equalsIgnoreCase("." + typed)) return p.getScoreboardName();
		return typed;
	}

	private static void tell(MinecraftServer server, String name, String message) {
		for (ServerPlayer p : server.getPlayerList().getPlayers()) {
			if (p.getScoreboardName().equalsIgnoreCase(name)) p.sendSystemMessage(Component.literal(message).withStyle(ChatFormatting.GOLD));
		}
	}

	private static void reply(CommandSourceStack source, String message) {
		source.sendSuccess(() -> Component.literal(message).withStyle(ChatFormatting.GOLD), false);
	}

	private static int setMode(ServerPlayer player, String mode) {
		if (mode.equals("all")) data.modes.remove(player.getStringUUID());
		else data.modes.put(player.getStringUUID(), mode);
		save();
		player.sendSystemMessage(Component.literal(switch (mode) {
			case "discord" -> "Focus: Discord. Only Discord chat shows, plus clan chat and private messages. /focus all turns it off.";
			case "mention" -> "Focus: mentions. Only chat that names you shows, plus clan chat and private messages. /focus all turns it off.";
			case "discord+mention" -> "Focus: Discord and mentions. Only Discord chat and chat that names you shows, plus clan chat and private messages. /focus all turns it off.";
			default -> "Focus off. You see all chat.";
		}).withStyle(ChatFormatting.GOLD));
		return 1;
	}

	// ---- saving ----

	private static void load(MinecraftServer server) {
		Path world = server.getWorldPath(LevelResource.ROOT);
		file = world.resolve("chat.json");
		data = new Saved();
		try {
			if (Files.exists(file)) {
				data = GSON.fromJson(Files.readString(file), Saved.class);
			} else if (Files.exists(world.resolve("clans.json"))) {
				// focus used to be kept with the clans
				var clans = com.google.gson.JsonParser.parseString(Files.readString(world.resolve("clans.json"))).getAsJsonObject();
				if (clans.has("focused")) clans.getAsJsonArray("focused").forEach(id -> data.modes.put(id.getAsString(), "mention"));
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.error("Could not read {}, chat settings will not be saved until it is fixed", file, e);
			data = new Saved();
			file = null;
		}
	}

	private static void save() {
		if (file == null) return;
		try {
			Files.writeString(file, GSON.toJson(data));
		} catch (IOException e) {
			LOGGER.error("Could not save {}", file, e);
		}
	}
}
