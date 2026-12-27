package net.yuanmiranda.clan;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** /clan. Tags are set by running Custom Names' /name command as the server, so players need no extra permission. */
public class ClanMod implements ModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("clans");
	private static final Gson GSON = new Gson();
	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH).withZone(ZoneId.systemDefault());
	// tags go on a moment after joining, once the player can be found by commands
	private static final int TAG_DELAY_TICKS = 20;

	private Clans data = new Clans();
	private Path file; // null if the saved file could not be read, so it is never overwritten
	private final Map<UUID, Integer> toTag = new HashMap<>();

	// players whose ordinary chat goes to their clan, until they toggle it off or log out
	private final java.util.Set<UUID> clanChat = new java.util.HashSet<>();

	// players who only see public chat that names them
	private static final java.util.Set<String> focused = new java.util.HashSet<>();

	private static ClanMod instance;

	/** Sends a message typed with clan chat on to the clan. True means it must not reach public chat. */
	public static boolean takeClanChat(ServerPlayer sender, String message) {
		if (instance == null || !instance.clanChat.contains(sender.getUUID())) return false;
		Clans.Clan clan = instance.data.of(sender.getStringUUID());
		if (clan != null) {
			instance.say(sender.level().getServer(), clan, sender, message);
		} else {
			// never turn a message meant for a clan into a public one
			instance.clanChat.remove(sender.getUUID());
			sender.sendSystemMessage(text("You are no longer in a clan, so that was not sent. Clan chat is off."));
		}
		return true;
	}

	/** Whether public chat from someone else is kept from this player. */
	public static boolean hidesChat(ServerPlayer player, String message) {
		if (!focused.contains(player.getStringUUID())) return false;
		String name = Pattern.quote(player.getScoreboardName());
		return !Pattern.compile("(?<![A-Za-z0-9_])" + name + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE).matcher(message).find();
	}

	@Override
	public void onInitialize() {
		instance = this;
		ServerLifecycleEvents.SERVER_STARTING.register(this::load);
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> save());
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
			dispatcher.register(commands());
			dispatcher.register(chatCommand("cc"));
			dispatcher.register(literal("focus").executes(run(this, (c, server, player, id) -> {
				boolean on = !focused.remove(id);
				if (on) focused.add(id);
				player.sendSystemMessage(on
						? Component.empty().append(text("Focus on. Public chat is hidden unless it says your name. Clan chat and private messages still show.")).append(button("Off", "/focus"))
						: text("Focus off. You see all chat."));
			})));
		});
		ServerLivingEntityEvents.ALLOW_DAMAGE.register((victim, source, amount) -> !friendlyHit(victim, source));
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
				toTag.put(handler.getPlayer().getUUID(), server.getTickCount() + TAG_DELAY_TICKS));
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			clanChat.remove(handler.getPlayer().getUUID());
			seen(handler.getPlayer());
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			var due = toTag.entrySet().iterator();
			while (due.hasNext()) {
				var entry = due.next();
				if (entry.getValue() > server.getTickCount()) continue;
				due.remove();
				ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
				if (player != null) welcome(server, player);
			}
		});
	}

	/**
	 * A melee hit or projectile between clanmates whose clan has pvp off.
	 * Explosions, lava and the like are left alone, whoever caused them.
	 */
	private boolean friendlyHit(LivingEntity victim, DamageSource source) {
		if (!(victim instanceof ServerPlayer target) || !(source.getEntity() instanceof ServerPlayer attacker) || target == attacker) return false;
		if (source.getDirectEntity() != attacker && !(source.getDirectEntity() instanceof Projectile)) return false;
		Clans.Clan clan = data.of(target.getStringUUID());
		return clan != null && !clan.pvp && clan.members.containsKey(attacker.getStringUUID());
	}

	// ---- saving ----

	private void load(MinecraftServer server) {
		file = server.getWorldPath(LevelResource.ROOT).resolve("clans.json");
		data = new Clans();
		tagged.clear();
		focused.clear();
		toTag.clear();
		try {
			if (Files.exists(file)) {
				JsonObject saved = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
				data = GSON.fromJson(saved, Clans.class);
				if (saved.has("tagged")) saved.getAsJsonArray("tagged").forEach(id -> tagged.add(id.getAsString()));
				if (saved.has("focused")) saved.getAsJsonArray("focused").forEach(id -> focused.add(id.getAsString()));
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.error("Could not read {}, clans will not be saved until it is fixed", file, e);
			file = null;
		}
	}

	// players whose prefix came from this mod, so leaving a clan clears only those
	private final java.util.Set<String> tagged = new java.util.HashSet<>();

	private void save() {
		if (file == null) return;
		try {
			JsonObject saved = GSON.toJsonTree(data).getAsJsonObject();
			saved.add("tagged", GSON.toJsonTree(tagged));
			saved.add("focused", GSON.toJsonTree(focused));
			Path temporary = file.resolveSibling("clans.json.tmp");
			Files.writeString(temporary, GSON.toJson(saved));
			Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			LOGGER.error("Could not save {}", file, e);
		}
	}

	// ---- tags ----

	private void runAsServer(MinecraftServer server, String command) {
		try {
			server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack().withSuppressedOutput());
		} catch (CommandSyntaxException e) {
			LOGGER.warn("Custom Names refused '{}': {}", command, e.getMessage());
		}
	}

	private void tag(MinecraftServer server, String id) {
		ServerPlayer player = server.getPlayerList().getPlayer(UUID.fromString(id));
		if (player == null) return; // done when they join
		// by name: a UUID counts as selecting any entity, which the command refuses
		String target = player.getScoreboardName();
		if (server.getCommands().getDispatcher().getRoot().getChild("name") == null) {
			LOGGER.warn("Custom Names is not installed, so clan tags are not shown");
			return;
		}
		Clans.Clan clan = data.of(id);
		if (clan != null) {
			// [Clan | Rank], at most 32 visible characters, which is all Custom Names allows.
			// It cuts a name at the first ordinary space, so these are non-breaking ones.
			// The gold and yellow are defaults: colour codes in the clan or rank name come after and win.
			String rank = clan.showRanks ? "&8\u00a0|\u00a0&e" + clan.rankOf(clan.members.get(id)).name : "";
			runAsServer(server, "name other prefix " + target + " &8[&6" + clan.name + rank + "&8]");
			tagged.add(id);
		} else if (tagged.remove(id)) {
			runAsServer(server, "name other prefix " + target);
		}
	}

	private void tagAll(MinecraftServer server, Iterable<String> ids) {
		ids.forEach(id -> tag(server, id));
	}

	// ---- messages ----

	private static Component text(String message) {
		return Component.literal(message).withStyle(ChatFormatting.GOLD);
	}

	/** Turns & formatting codes into real chat colours. */
	private static Component styled(String raw) {
		MutableComponent out = Component.empty();
		List<ChatFormatting> formats = new ArrayList<>();
		Integer hex = null;
		StringBuilder part = new StringBuilder();
		for (int i = 0; i <= raw.length(); i++) {
			boolean code = i < raw.length() - 1 && raw.charAt(i) == '&'
					&& Clans.visible(raw.substring(i, Math.min(raw.length(), i + (raw.charAt(i + 1) == '#' ? 8 : 2)))).isEmpty();
			if (i < raw.length() && !code) {
				part.append(raw.charAt(i));
				continue;
			}
			if (!part.isEmpty()) {
				MutableComponent piece = Component.literal(part.toString()).withStyle(formats.toArray(ChatFormatting[]::new));
				if (hex != null) {
					int colour = hex;
					piece.withStyle(style -> style.withColor(colour));
				}
				out.append(piece);
				part.setLength(0);
			}
			if (!code) continue;
			if (raw.charAt(i + 1) == '#' && i + 8 <= raw.length()) {
				formats.clear();
				hex = Integer.parseInt(raw.substring(i + 2, i + 8), 16);
				i += 7;
				continue;
			}
			ChatFormatting format = ChatFormatting.getByCode(raw.charAt(i + 1));
			if (format != null) {
				// a colour or reset starts afresh, a style adds to what is there
				if (format.ordinal() < ChatFormatting.OBFUSCATED.ordinal() || format == ChatFormatting.RESET) {
					formats.clear();
					hex = null;
				}
				formats.add(format);
			}
			i++;
		}
		return out;
	}

	private static MutableComponent button(String label, String command) {
		return Component.literal(" [" + label + "]").withStyle(style -> style
				.withColor(ChatFormatting.YELLOW)
				.withClickEvent(new ClickEvent.RunCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
	}

	/** A button that only types the command, for actions a misclick should not do. */
	private static MutableComponent fill(String label, String command) {
		return Component.literal(" [" + label + "]").withStyle(style -> style
				.withColor(ChatFormatting.RED)
				.withClickEvent(new ClickEvent.SuggestCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("Press Enter to run " + command))));
	}

	/** To the player now, or when they next join. */
	private void tell(MinecraftServer server, String id, String message) {
		ServerPlayer player = server.getPlayerList().getPlayer(UUID.fromString(id));
		if (player != null) player.sendSystemMessage(text(message));
		else data.mail.computeIfAbsent(id, k -> new ArrayList<>()).add(message);
	}

	private void announce(MinecraftServer server, Clans.Clan clan, String message) {
		clan.members.keySet().forEach(id -> tell(server, id, message));
	}

	/** Only online clanmates see it. The server console gets a copy. */
	private void say(MinecraftServer server, Clans.Clan clan, ServerPlayer sender, String message) {
		String name = sender.getName().getString();
		Component line = colored("[Clan] ", ChatFormatting.DARK_AQUA)
				.append(colored(name + ": ", ChatFormatting.AQUA))
				.append(colored(message, ChatFormatting.WHITE));
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (clan.members.containsKey(player.getStringUUID())) player.sendSystemMessage(line);
		}
		LOGGER.info("[{}] {}: {}", Clans.visible(clan.name), name, message);
	}

	/** With a message it sends it; without one it switches clan chat on or off. */
	private LiteralArgumentBuilder<CommandSourceStack> chatCommand(String name) {
		return literal(name)
				.executes(run(this, (c, server, player, id) -> {
					boolean on = !clanChat.remove(player.getUUID());
					if (on) {
						data.require(id);
						clanChat.add(player.getUUID());
					}
					player.sendSystemMessage(on
							? Component.empty().append(text("Clan chat on. What you type now only goes to your clan.")).append(button("Off", "/cc"))
							: text("Clan chat off. You are talking to everyone."));
				}))
				.then(rest("message").executes(run(this, (c, server, player, id) ->
						say(server, data.require(id), player, arg(c, "message")))));
	}

	private Component request(Clans.Clan clan, String by) {
		String name = Clans.visible(clan.name);
		return Component.empty().append(text(by + " wants to add you to ")).append(styled(clan.name))
				.append(button("Accept", "/clan accept " + name)).append(button("Decline", "/clan decline " + name));
	}

	private void welcome(MinecraftServer server, ServerPlayer player) {
		String id = player.getStringUUID();
		seen(player);
		tag(server, id);
		List<String> mail = data.mail.remove(id);
		if (mail != null) mail.forEach(message -> player.sendSystemMessage(text(message)));
		for (Clans.Clan clan : data.clans) {
			if (clan.requests.containsKey(id)) player.sendSystemMessage(request(clan, "A clan officer"));
		}
		save();
	}

	private void seen(ServerPlayer player) {
		Clans.Clan clan = data.of(player.getStringUUID());
		if (clan == null) return;
		Clans.Member member = clan.members.get(player.getStringUUID());
		member.lastSeen = Instant.now().getEpochSecond();
		member.name = player.getName().getString();
		save();
	}

	// ---- commands ----

	private interface Action {
		void run(CommandContext<CommandSourceStack> c, MinecraftServer server, ServerPlayer player, String id) throws CommandSyntaxException;
	}

	/** Runs an action for a player, saves, and reports anything refused. */
	private static com.mojang.brigadier.Command<CommandSourceStack> run(ClanMod mod, Action action) {
		return c -> {
			ServerPlayer player = c.getSource().getPlayerOrException();
			try {
				action.run(c, c.getSource().getServer(), player, player.getStringUUID());
				mod.save();
				return 1;
			} catch (Clans.Refused e) {
				c.getSource().sendFailure(Component.literal(e.getMessage()));
				return 0;
			}
		};
	}

	private static LiteralArgumentBuilder<CommandSourceStack> literal(String name) {
		return Commands.literal(name);
	}

	private static RequiredArgumentBuilder<CommandSourceStack, String> word(String name) {
		return Commands.argument(name, StringArgumentType.word());
	}

	private static RequiredArgumentBuilder<CommandSourceStack, String> rest(String name) {
		return Commands.argument(name, StringArgumentType.greedyString());
	}

	private static String arg(CommandContext<CommandSourceStack> c, String name) {
		return StringArgumentType.getString(c, name);
	}

	/** <player> completed from the names in the sender's clan. */
	private RequiredArgumentBuilder<CommandSourceStack, String> memberArgument() {
		return word("player").suggests((c, b) -> {
			Clans.Clan clan = data.of(c.getSource().getPlayerOrException().getStringUUID());
			return SharedSuggestionProvider.suggest(clan == null ? List.of() : clan.members.values().stream().map(m -> m.name).toList(), b);
		});
	}

	private RequiredArgumentBuilder<CommandSourceStack, String> rankArgument() {
		return word("rank").suggests((c, b) -> {
			Clans.Clan clan = data.of(c.getSource().getPlayerOrException().getStringUUID());
			return SharedSuggestionProvider.suggest(clan == null ? List.of() : clan.ranks.stream().map(r -> Clans.visible(r.name)).toList(), b);
		});
	}

	private RequiredArgumentBuilder<CommandSourceStack, String> clanArgument() {
		return word("clan").suggests((c, b) ->
				SharedSuggestionProvider.suggest(data.clans.stream().map(clan -> Clans.visible(clan.name)).toList(), b));
	}

	private LiteralArgumentBuilder<CommandSourceStack> rankChange(String name, int step) {
		Action change = (c, server, player, id) -> {
			String rankName = c.getNodes().stream().anyMatch(n -> n.getNode().getName().equals("rank")) ? arg(c, "rank") : null;
			String target = data.changeRank(id, arg(c, "player"), rankName, step);
			Clans.Clan clan = data.of(id);
			Clans.Member member = clan.members.get(target);
			announce(server, clan, member.name + " was " + name + "d to " + Clans.visible(clan.rankOf(member).name) + ".");
			tag(server, target);
		};
		return literal(name).then(memberArgument().executes(run(this, change)).then(rankArgument().executes(run(this, change))));
	}

	private LiteralArgumentBuilder<CommandSourceStack> commands() {
		return literal("clan")
				.executes(run(this, (c, server, player, id) -> help(player, id)))
				.then(literal("help").executes(run(this, (c, server, player, id) -> help(player, id))))
				.then(chatCommand("chat"))
				.then(literal("create").then(rest("name").executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.create(id, player.getName().getString(), arg(c, "name"), Instant.now().getEpochSecond());
					player.sendSystemMessage(Component.empty().append(text("Clan created: ")).append(styled(clan.name)));
					tag(server, id);
				}))))
				.then(literal("info")
						.executes(run(this, (c, server, player, id) -> info(server, player, data.require(id), false)))
						.then(literal("long").executes(run(this, (c, server, player, id) -> info(server, player, data.require(id), true))))
						.then(clanArgument()
								.executes(run(this, (c, server, player, id) -> info(server, player, named(arg(c, "clan")), false)))
								.then(literal("long").executes(run(this, (c, server, player, id) -> info(server, player, named(arg(c, "clan")), true))))))
				.then(literal("list").executes(run(this, (c, server, player, id) -> {
					if (data.clans.isEmpty()) player.sendSystemMessage(text("There are no clans yet."));
					for (Clans.Clan clan : data.clans) {
						player.sendSystemMessage(Component.empty().append(styled(clan.name))
								.append(text(" (" + clan.members.size() + ")"))
								.append(button("Info", "/clan info " + Clans.visible(clan.name))));
					}
				})))
				.then(literal("requests").executes(run(this, (c, server, player, id) -> {
					var open = data.clans.stream().filter(clan -> clan.requests.containsKey(id)).toList();
					if (open.isEmpty()) player.sendSystemMessage(text("You have no requests."));
					open.forEach(clan -> player.sendSystemMessage(request(clan, "A clan officer")));
				})))
				.then(literal("accept").then(clanArgument().executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.accept(id, player.getName().getString(), arg(c, "clan"), Instant.now().getEpochSecond());
					announce(server, clan, player.getName().getString() + " joined the clan.");
					tag(server, id);
				}))))
				.then(literal("decline").then(clanArgument().executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.find(arg(c, "clan"));
					if (clan == null || clan.requests.remove(id) == null) throw new Clans.Refused("You have no request from " + arg(c, "clan") + ".");
					player.sendSystemMessage(text("Request declined."));
					clan.members.keySet().stream().filter(clan::isOfficer)
							.forEach(officer -> tell(server, officer, player.getName().getString() + " declined the clan request."));
				}))))
				.then(literal("leave").executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.require(id);
					String successor = data.remove(clan, id);
					player.sendSystemMessage(text("You left the clan."));
					announce(server, clan, player.getName().getString() + " left the clan.");
					if (successor != null) announce(server, clan, successor + " is the new leader.");
					tag(server, id);
					tagAll(server, clan.members.keySet());
				})))
				.then(literal("add").then(Commands.argument("player", EntityArgument.player()).executes(run(this, (c, server, player, id) -> {
					ServerPlayer target = EntityArgument.getPlayer(c, "player");
					Clans.Clan clan = data.request(id, target.getStringUUID(), target.getName().getString());
					target.sendSystemMessage(request(clan, player.getName().getString()));
					player.sendSystemMessage(text("Request sent to " + target.getName().getString() + "."));
				}))))
				.then(literal("cancel").then(word("player").suggests((c, b) -> {
					Clans.Clan clan = data.of(c.getSource().getPlayerOrException().getStringUUID());
					return SharedSuggestionProvider.suggest(clan == null ? List.of() : clan.requests.values(), b);
				}).executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.requireOfficer(id);
					String target = clan.requests.entrySet().stream().filter(e -> e.getValue().equalsIgnoreCase(arg(c, "player")))
							.map(Map.Entry::getKey).findFirst().orElseThrow(() -> new Clans.Refused("No request is waiting for that player."));
					clan.requests.remove(target);
					tell(server, target, "The request from " + Clans.visible(clan.name) + " was withdrawn.");
					player.sendSystemMessage(text("Request withdrawn."));
				}))))
				.then(literal("kick").then(memberArgument().executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.require(id);
					String name = arg(c, "player");
					String target = data.kick(id, name);
					tell(server, target, "You were kicked from " + Clans.visible(clan.name) + ".");
					announce(server, clan, name + " was kicked from the clan.");
					tag(server, target);
				}))))
				.then(rankChange("promote", -1))
				.then(rankChange("demote", 1))
				.then(literal("transfer").then(memberArgument().executes(run(this, (c, server, player, id) -> {
					String target = data.transfer(id, arg(c, "player"));
					Clans.Clan clan = data.of(id);
					announce(server, clan, clan.members.get(target).name + " is the new leader.");
					tag(server, id);
					tag(server, target);
				}))))
				.then(literal("name").then(rest("name").executes(run(this, (c, server, player, id) -> {
					Clans.Clan clan = data.requireLeader(id);
					data.rename(clan, arg(c, "name"));
					announce(server, clan, "The clan is now called " + Clans.visible(clan.name) + ".");
					tagAll(server, clan.members.keySet());
				}))))
				.then(literal("description")
						.then(literal("clear").executes(run(this, (c, server, player, id) -> {
							Clans.Clan clan = data.requireLeader(id);
							data.describe(clan, "");
							player.sendSystemMessage(text("Description removed."));
						})))
						.then(rest("text").executes(run(this, (c, server, player, id) -> {
							Clans.Clan clan = data.requireLeader(id);
							data.describe(clan, arg(c, "text"));
							announce(server, clan, "The clan description was updated.");
						}))))
				.then(literal("pvp").then(word("on|off")
						.suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("on", "off"), b))
						.executes(run(this, (c, server, player, id) -> {
							String value = arg(c, "on|off");
							if (!value.equals("on") && !value.equals("off")) throw new Clans.Refused("Use on or off.");
							Clans.Clan clan = data.requireLeader(id);
							clan.pvp = value.equals("on");
							announce(server, clan, "PvP between clanmates is now " + value + ".");
						}))))
				.then(literal("disband")
						.executes(run(this, (c, server, player, id) -> {
							data.requireLeader(id);
							player.sendSystemMessage(Component.empty().append(text("Delete your clan for good?")).append(button("Confirm", "/clan disband confirm")));
						}))
						.then(literal("confirm").executes(run(this, (c, server, player, id) -> {
							Clans.Clan clan = data.requireLeader(id);
							data.clans.remove(clan);
							announce(server, clan, Clans.visible(clan.name) + " was disbanded.");
							tagAll(server, clan.members.keySet());
						}))))
				.then(literal("rank")
						.then(literal("list").executes(run(this, (c, server, player, id) -> {
							for (Clans.Rank rank : data.require(id).ranks) player.sendSystemMessage(styled(rank.name));
						})))
						.then(literal("add").then(rest("name").executes(run(this, (c, server, player, id) -> {
							Clans.Clan clan = data.requireLeader(id);
							data.addRank(clan, arg(c, "name"));
							announce(server, clan, "New officer rank: " + Clans.visible(arg(c, "name")) + ".");
						}))))
						.then(literal("remove").then(rankArgument().executes(run(this, (c, server, player, id) -> {
							Clans.Clan clan = data.requireLeader(id);
							data.removeRank(clan, arg(c, "rank"));
							announce(server, clan, "The rank " + arg(c, "rank") + " was removed.");
							tagAll(server, clan.members.keySet());
						}))))
						.then(literal("move").then(rankArgument().then(word("direction")
								.suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("up", "down"), b))
								.executes(run(this, (c, server, player, id) -> {
									Clans.Clan clan = data.requireLeader(id);
									data.moveRank(clan, arg(c, "rank"), arg(c, "direction"));
									announce(server, clan, "The rank " + arg(c, "rank") + " moved " + arg(c, "direction") + ".");
								})))))
						.then(literal("name").then(rankArgument().then(rest("name").executes(run(this, (c, server, player, id) -> {
							Clans.Clan clan = data.requireLeader(id);
							data.renameRank(clan, arg(c, "rank"), arg(c, "name"));
							announce(server, clan, "The rank " + arg(c, "rank") + " is now " + Clans.visible(arg(c, "name")) + ".");
							tagAll(server, clan.members.keySet());
						})))))
						.then(literal("show").then(word("on|off")
								.suggests((c, b) -> SharedSuggestionProvider.suggest(List.of("on", "off"), b))
								.executes(run(this, (c, server, player, id) -> {
									String value = arg(c, "on|off");
									if (!value.equals("on") && !value.equals("off")) throw new Clans.Refused("Use on or off.");
									Clans.Clan clan = data.requireLeader(id);
									clan.showRanks = value.equals("on");
									announce(server, clan, "Ranks in tags are now " + value + ".");
									tagAll(server, clan.members.keySet());
								})))));
	}

	private static MutableComponent colored(String message, ChatFormatting colour) {
		return Component.literal(message).withStyle(colour);
	}

	private Clans.Clan named(String name) {
		Clans.Clan clan = data.find(name);
		if (clan == null) throw new Clans.Refused("There is no clan called " + name + ".");
		return clan;
	}

	/** detailed adds when each member joined and who added them. */
	private void info(MinecraftServer server, ServerPlayer viewer, Clans.Clan clan, boolean detailed) {
		long now = Instant.now().getEpochSecond();
		long online = clan.members.keySet().stream().filter(id -> server.getPlayerList().getPlayer(UUID.fromString(id)) != null).count();
		viewer.sendSystemMessage(colored("◆ ", ChatFormatting.GOLD)
				.append(Component.empty().withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD).append(styled(clan.name))));
		if (clan.description != null) {
			viewer.sendSystemMessage(Component.empty().withStyle(ChatFormatting.ITALIC).append(styled(clan.description)));
		}
		viewer.sendSystemMessage(colored("Created: ", ChatFormatting.GRAY)
				.append(colored(DATE.format(Instant.ofEpochSecond(clan.created)) + " by " + clan.createdBy, ChatFormatting.WHITE)));
		viewer.sendSystemMessage(colored("Members: ", ChatFormatting.GRAY)
				.append(colored(String.valueOf(clan.members.size()), ChatFormatting.WHITE))
				.append(colored(" (" + online + " online)", ChatFormatting.GREEN)));
		viewer.sendSystemMessage(colored("Clan PvP: ", ChatFormatting.GRAY)
				.append(colored(clan.pvp ? "on" : "off", ChatFormatting.WHITE)));
		for (Clans.Rank rank : clan.ranks) {
			var holders = clan.members.entrySet().stream().filter(e -> e.getValue().rank == rank.id).toList();
			if (holders.isEmpty()) continue;
			// the rank's own colours win over the yellow
			viewer.sendSystemMessage(Component.empty().withStyle(ChatFormatting.YELLOW).append(styled(rank.name)));
			for (var entry : holders) {
				Clans.Member member = entry.getValue();
				boolean here = server.getPlayerList().getPlayer(UUID.fromString(entry.getKey())) != null;
				MutableComponent row = colored("  " + member.name, here ? ChatFormatting.GREEN : ChatFormatting.GRAY)
						.append(colored(here ? "  online" : "  seen " + ago(now - member.lastSeen), ChatFormatting.DARK_GRAY));
				// buttons for what this viewer may do to this member
				String me = viewer.getStringUUID();
				if (clan.members.containsKey(me) && !entry.getKey().equals(me)) {
					boolean leader = clan.isLeader(me);
					if (leader) {
						if (clan.level(member) > 1) row.append(button("▲", "/clan promote " + member.name));
						if (clan.level(member) < clan.ranks.size() - 1) row.append(button("▼", "/clan demote " + member.name));
					}
					if (leader || clan.isOfficer(me) && !clan.isOfficer(entry.getKey())) {
						row.append(fill("Kick", "/clan kick " + member.name));
					}
				}
				viewer.sendSystemMessage(row);
				if (!detailed) continue;
				String added = member.addedBy.equalsIgnoreCase(member.name) ? "" : ", added by " + member.addedBy;
				viewer.sendSystemMessage(colored("    joined " + DATE.format(Instant.ofEpochSecond(member.joined)) + added,
						ChatFormatting.DARK_GRAY));
			}
		}
		String me = viewer.getStringUUID();
		String which = "/clan info " + Clans.visible(clan.name);
		MutableComponent actions = Component.empty().append(detailed ? button("Short", which) : button("Details", which + " long"));
		if (clan.members.containsKey(me)) {
			actions.append(button("Ranks", "/clan rank list"));
			if (clan.isOfficer(me)) actions.append(button("Add", "/clan add ").withStyle(style -> style
					.withClickEvent(new ClickEvent.SuggestCommand("/clan add "))
					.withHoverEvent(new HoverEvent.ShowText(Component.literal("Type a player's name")))));
			actions.append(fill("Leave", "/clan leave"));
			if (clan.isLeader(me)) actions.append(fill("Disband", "/clan disband"));
		}
		viewer.sendSystemMessage(actions);
	}

	private static String ago(long seconds) {
		if (seconds < 3600) return Math.max(1, seconds / 60) + "m ago";
		if (seconds < 86400) return seconds / 3600 + "h ago";
		return seconds / 86400 + "d ago";
	}

	/** Lists what this player may use now. Hover for an example, click to type it. */
	private void help(ServerPlayer player, String id) {
		Clans.Clan clan = data.of(id);
		boolean member = clan != null;
		boolean officer = member && clan.isOfficer(id);
		boolean leader = member && clan.isLeader(id);
		if (!member) line(player, "create <name>", "Make a clan", "/clan create &cWolves");
		line(player, "info [clan] [long]", "Show a clan, long adds join details", "/clan info Wolves long");
		line(player, "list", "Show all clans", "/clan list");
		if (!member) {
			line(player, "requests", "Show requests waiting for you", "/clan requests");
			line(player, "accept <clan>", "Join a clan that asked you", "/clan accept Wolves");
			line(player, "decline <clan>", "Turn a request down", "/clan decline Wolves");
			return;
		}
		line(player, "leave", "Leave your clan", "/clan leave");
		line(player, "rank list", "Show your clan's ranks", "/clan rank list");
		line(player, "chat [message]", "Talk to your clan only, short: /cc", "/cc meet at spawn");
		if (officer) {
			line(player, "add <player>", "Ask a player to join", "/clan add Steve");
			line(player, "cancel <player>", "Withdraw a request", "/clan cancel Steve");
			line(player, "kick <player>", "Remove a player", "/clan kick Steve");
		}
		if (leader) {
			line(player, "promote <player> [rank]", "Move a player up", "/clan promote Steve");
			line(player, "demote <player> [rank]", "Move a player down", "/clan demote Steve");
			line(player, "rank add <name>", "Create an officer rank", "/clan rank add General");
			line(player, "rank remove <rank>", "Delete an officer rank", "/clan rank remove General");
			line(player, "rank move <rank> <up|down>", "Change the rank order", "/clan rank move General up");
			line(player, "rank name <rank> <name>", "Rename and colour a rank", "/clan rank name Leader &6Alpha");
			line(player, "rank show <on|off>", "Show or hide ranks in tags", "/clan rank show off");
			line(player, "description <text>", "Describe your clan", "/clan description We build big");
			line(player, "name <name>", "Change the clan name", "/clan name &9Wolves");
			line(player, "transfer <player>", "Hand over leadership", "/clan transfer Steve");
			line(player, "pvp <on|off>", "Let clanmates hit each other, or not", "/clan pvp off");
			line(player, "disband", "Delete the clan", "/clan disband");
		}
	}

	private static void line(ServerPlayer player, String usage, String description, String example) {
		player.sendSystemMessage(Component.literal("/clan " + usage).withStyle(style -> style
						.withColor(ChatFormatting.YELLOW)
						.withClickEvent(new ClickEvent.SuggestCommand("/clan " + usage.split(" [<\\[]")[0] + " "))
						.withHoverEvent(new HoverEvent.ShowText(Component.literal("Example: " + example))))
				.append(Component.literal(" - " + description).withStyle(ChatFormatting.GRAY)));
	}
}
