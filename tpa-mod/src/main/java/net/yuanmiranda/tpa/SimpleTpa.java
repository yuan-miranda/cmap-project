package net.yuanmiranda.tpa;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.IntegerArgumentType;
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
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

public class SimpleTpa implements ModInitializer {
	private static final Logger LOGGER = LoggerFactory.getLogger("simple-tpa");
	/** The times /tpatime can change, in seconds. */
	private enum Time {
		WARMUP("warmup", "Teleport countdown", 6, 0, 600),
		REQUEST("request", "Request expiry", 60, 10, 3600),
		COMBAT("combat", "Combat lock", 12, 0, 600);

		final String key, label;
		final int fallback, min, max;

		Time(String key, String label, int fallback, int min, int max) {
			this.key = key;
			this.label = label;
			this.fallback = fallback;
			this.min = min;
			this.max = max;
		}
	}

	private static final Path TIMES_FILE = FabricLoader.getInstance().getConfigDir().resolve("simple-tpa-times.json");
	private final Map<String, Integer> times = new TreeMap<>();

	private record Spot(String dimension, double x, double y, double z, float yaw, float pitch) {
		static Spot of(ServerPlayer p) {
			return new Spot(p.level().dimension().identifier().toString(), p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
		}
	}

	/** here = the sender asked the target to come to them */
	private record Request(UUID from, UUID to, boolean here, int expires) {}

	/** destination is read when the warmup ends, so tpa follows a player who moves */
	private record Warmup(int at, Supplier<Spot> destination) {}

	private final List<Request> requests = new ArrayList<>();
	private final Map<UUID, Warmup> warmups = new HashMap<>();
	private final Map<UUID, Spot> back = new HashMap<>();
	/** server tick when each player's fight with another player is over */
	private final Map<UUID, Integer> combat = new HashMap<>();
	private Map<String, Map<String, Spot>> homes = new HashMap<>();
	private Path homesFile;

	@Override
	public void onInitialize() {
		loadTimes();
		ServerLifecycleEvents.SERVER_STARTED.register(this::loadHomes);
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			requests.clear();
			warmups.clear();
			back.clear();
			combat.clear();
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			UUID id = handler.getPlayer().getUUID();
			warmups.remove(id);
			requests.removeIf(r -> r.from().equals(id) || r.to().equals(id));
		});
		ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
			if (blocked || !(entity instanceof ServerPlayer p)) return;
			cancel(p);
			// includes arrows and other things a player shot or threw
			if (source.getEntity() instanceof ServerPlayer attacker && attacker != p) {
				tag(p);
				tag(attacker);
			}
		});
		ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
			if (entity instanceof ServerPlayer p) {
				cancel(p);
				combat.remove(p.getUUID());
			}
		});
		ServerTickEvents.END_SERVER_TICK.register(this::tick);
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
			dispatcher.register(literal("tpa").then(playerArg().executes(c -> request(c, false))));
			dispatcher.register(literal("tpahere").then(playerArg().executes(c -> request(c, true))));
			dispatcher.register(literal("accept")
				.executes(c -> accept(c, null))
				.then(playerArg().executes(c -> accept(c, StringArgumentType.getString(c, "name")))));
			dispatcher.register(literal("deny")
				.executes(c -> deny(c, null))
				.then(playerArg().executes(c -> deny(c, StringArgumentType.getString(c, "name")))));
			// for staff: delete another player's home by name, also while they are offline
			dispatcher.register(literal("delhome")
				.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				.then(Commands.argument("player", GameProfileArgument.gameProfile())
					.then(word()
						.suggests((c, b) -> {
							Set<String> names = new java.util.TreeSet<>();
							for (var profile : GameProfileArgument.getGameProfiles(c, "player")) {
								names.addAll(homes.getOrDefault(profile.id().toString(), Map.of()).keySet());
							}
							return SharedSuggestionProvider.suggest(names, b);
						})
						.executes(this::deleteOthersHome))));
			// run by the cmap mod when a home is deleted on the web map
			dispatcher.register(literal("removehome")
				.requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
				.then(Commands.argument("owner", StringArgumentType.word())
					.then(Commands.argument("name", StringArgumentType.word())
						.then(Commands.argument("x", IntegerArgumentType.integer())
							.then(Commands.argument("z", IntegerArgumentType.integer())
								.executes(this::removeHome))))));
			dispatcher.register(literal("home")
				.executes(this::listHomes)
				.then(literal("list").executes(this::listHomes))
				.then(literal("set").then(word().executes(this::setHome)))
				.then(literal("delete").then(word()
					.suggests((c, b) -> SharedSuggestionProvider.suggest(homesOf(c.getSource().getPlayerOrException()).keySet(), b))
					.executes(this::deleteHome)))
				.then(word()
					.suggests((c, b) -> SharedSuggestionProvider.suggest(homesOf(c.getSource().getPlayerOrException()).keySet(), b))
					.executes(this::goHome)));
			dispatcher.register(literal("back").executes(this::goBack));
			var tpatime = literal("tpatime")
				.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				.executes(this::showTimes);
			for (Time time : Time.values()) {
				tpatime.then(literal(time.key).then(Commands.argument("seconds", IntegerArgumentType.integer(time.min, time.max))
					.suggests((c, b) -> SharedSuggestionProvider.suggest(presets(time), b))
					.executes(c -> setTime(c, time))));
			}
			dispatcher.register(tpatime);
			// not /spawn, which Carpet already uses
			dispatcher.register(literal("worldspawn").executes(this::spawn));
		});
	}

	private int seconds(Time time) {
		return times.getOrDefault(time.key, time.fallback);
	}

	private static List<String> presets(Time time) {
		return switch (time) {
			case WARMUP -> List.of("0", "3", "6", "10", "15", "30");
			case REQUEST -> List.of("30", "60", "120", "300", "600");
			case COMBAT -> List.of("0", "12", "15", "30", "60");
		};
	}

	private int showTimes(CommandContext<CommandSourceStack> c) {
		for (Time time : Time.values()) {
			c.getSource().sendSuccess(() -> Component.literal(time.label + " (" + time.key + "): " + seconds(time) + " seconds"), false);
		}
		return 1;
	}

	private int setTime(CommandContext<CommandSourceStack> c, Time time) {
		int value = IntegerArgumentType.getInteger(c, "seconds");
		times.put(time.key, value);
		try {
			Files.writeString(TIMES_FILE, new Gson().toJson(times));
		} catch (IOException e) {
			c.getSource().sendFailure(Component.literal("Could not save it, so a restart will undo this: " + e.getMessage()));
		}
		c.getSource().sendSuccess(() -> Component.literal(time.label + ": " + value + " seconds"), true);
		return 1;
	}

	private void loadTimes() {
		if (!Files.exists(TIMES_FILE)) return;
		try {
			Map<String, Integer> read = new Gson().fromJson(Files.readString(TIMES_FILE),
				new TypeToken<TreeMap<String, Integer>>() {}.getType());
			if (read == null) return;
			for (Time time : Time.values()) {
				Integer value = read.get(time.key);
				if (value != null && value >= time.min && value <= time.max) times.put(time.key, value);
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Could not read {}, using the default times: {}", TIMES_FILE, e.toString());
		}
	}

	private static LiteralArgumentBuilder<CommandSourceStack> literal(String name) {
		return Commands.literal(name);
	}

	private static RequiredArgumentBuilder<CommandSourceStack, String> word() {
		return Commands.argument("name", StringArgumentType.word());
	}

	private static RequiredArgumentBuilder<CommandSourceStack, String> playerArg() {
		return word().suggests((c, b) -> SharedSuggestionProvider.suggest(c.getSource().getOnlinePlayerNames(), b));
	}

	private static void say(ServerPlayer p, String text) {
		p.sendSystemMessage(Component.literal(text));
	}

	private static Component button(String label, String command, ChatFormatting colour) {
		return Component.literal("[" + label + "]").withStyle(style -> style
			.withColor(colour)
			.withBold(true)
			.withClickEvent(new ClickEvent.RunCommand(command))
			.withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
	}

	private static String name(ServerPlayer p) {
		return p.getGameProfile().name();
	}

	private int request(CommandContext<CommandSourceStack> c, boolean here) throws CommandSyntaxException {
		ServerPlayer from = c.getSource().getPlayerOrException();
		String targetName = StringArgumentType.getString(c, "name");
		MinecraftServer server = c.getSource().getServer();
		ServerPlayer to = server.getPlayerList().getPlayerByName(targetName);
		if (to == null) {
			say(from, targetName + " is not online.");
			return 0;
		}
		if (to == from) {
			say(from, "You cannot send a request to yourself.");
			return 0;
		}
		requests.removeIf(r -> r.from().equals(from.getUUID()) && r.to().equals(to.getUUID()));
		requests.add(new Request(from.getUUID(), to.getUUID(), here, server.getTickCount() + seconds(Time.REQUEST) * 20));
		from.sendSystemMessage(Component.literal("Request sent to " + name(to) + ". ")
			.append(button("Cancel", "/deny " + name(to), ChatFormatting.RED)));
		// the text keeps the command for Bedrock players, who cannot press buttons
		to.sendSystemMessage(Component.literal(name(from) + (here ? " wants you to teleport to them." : " wants to teleport to you.")
				+ " Type /accept " + name(from) + " within " + seconds(Time.REQUEST) + " seconds. ")
			.append(button("Accept", "/accept " + name(from), ChatFormatting.GREEN))
			.append(Component.literal(" "))
			.append(button("Deny", "/deny " + name(from), ChatFormatting.RED)));
		return 1;
	}

	private int accept(CommandContext<CommandSourceStack> c, String wanted) throws CommandSyntaxException {
		ServerPlayer to = c.getSource().getPlayerOrException();
		MinecraftServer server = c.getSource().getServer();
		// newest first
		for (Request r : requests.reversed()) {
			if (!r.to().equals(to.getUUID()) || r.expires() <= server.getTickCount()) continue;
			ServerPlayer from = server.getPlayerList().getPlayer(r.from());
			if (from == null || (wanted != null && !name(from).equalsIgnoreCase(wanted))) continue;
			ServerPlayer mover = r.here() ? to : from;
			// keep the request, so it can be accepted once the fight is over
			int wait = combatSeconds(mover);
			if (wait > 0) {
				say(to, (mover == to ? "You are" : name(mover) + " is") + " in combat. Try again in " + wait + " seconds.");
				return 0;
			}
			requests.remove(r);
			UUID anchor = r.here() ? r.from() : r.to();
			say(r.here() ? from : to, "Request accepted.");
			start(mover, () -> {
				ServerPlayer p = server.getPlayerList().getPlayer(anchor);
				return p == null || !p.isAlive() ? null : Spot.of(p);
			});
			return 1;
		}
		say(to, "You have no request" + (wanted == null ? "." : " from " + wanted + "."));
		return 0;
	}

	private Map<String, Spot> homesOf(ServerPlayer p) {
		return homes.computeIfAbsent(p.getUUID().toString(), k -> new TreeMap<>());
	}

	private int setHome(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		String home = StringArgumentType.getString(c, "name");
		if (home.equals("set") || home.equals("list") || home.equals("delete")) {
			say(p, "A home cannot be called " + home + ".");
			return 0;
		}
		homesOf(p).put(home, Spot.of(p));
		saveHomes();
		say(p, "Home " + home + " set.");
		return 1;
	}

	private int deleteHome(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		String home = StringArgumentType.getString(c, "name");
		if (homesOf(p).remove(home) == null) {
			say(p, "You have no home called " + home + ".");
			return 0;
		}
		saveHomes();
		say(p, "Home " + home + " deleted.");
		return 1;
	}

	private int deleteOthersHome(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		String home = StringArgumentType.getString(c, "name");
		int deleted = 0;
		for (var profile : GameProfileArgument.getGameProfiles(c, "player")) {
			Map<String, Spot> theirs = homes.get(profile.id().toString());
			if (theirs == null || theirs.remove(home) == null) {
				String list = theirs == null || theirs.isEmpty() ? "none" : String.join(", ", theirs.keySet());
				c.getSource().sendFailure(Component.literal(profile.name() + " has no home called " + home + ". Their homes: " + list));
				continue;
			}
			saveHomes();
			deleted++;
			c.getSource().sendSuccess(() -> Component.literal("Deleted " + profile.name() + "'s home " + home + "."), false);
			ServerPlayer p = c.getSource().getServer().getPlayerList().getPlayer(profile.id());
			if (p != null) say(p, "Staff deleted your home " + home + ".");
		}
		return deleted;
	}

	/** Turns down requests to you. With nothing to turn down, or a name you asked, takes back your own. */
	private int deny(CommandContext<CommandSourceStack> c, String wanted) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		MinecraftServer server = c.getSource().getServer();
		int denied = 0;
		for (var iterator = requests.iterator(); iterator.hasNext();) {
			Request r = iterator.next();
			if (!r.to().equals(p.getUUID())) continue;
			ServerPlayer from = server.getPlayerList().getPlayer(r.from());
			if (from == null || (wanted != null && !name(from).equalsIgnoreCase(wanted))) continue;
			iterator.remove();
			say(from, name(p) + " denied your request.");
			say(p, "Denied the request from " + name(from) + ".");
			denied++;
		}
		if (denied > 0) return denied;
		boolean cancelled = requests.removeIf(r -> {
			if (!r.from().equals(p.getUUID())) return false;
			ServerPlayer to = server.getPlayerList().getPlayer(r.to());
			return wanted == null || (to != null && name(to).equalsIgnoreCase(wanted));
		});
		say(p, cancelled ? "Your request was cancelled." : "You have no request" + (wanted == null ? "." : " with " + wanted + "."));
		return cancelled ? 1 : 0;
	}

	private int removeHome(CommandContext<CommandSourceStack> c) {
		String owner = StringArgumentType.getString(c, "owner");
		String home = StringArgumentType.getString(c, "name");
		Map<String, Spot> theirs = homes.get(owner);
		Spot spot = theirs == null ? null : theirs.get(home);
		// the position makes sure a home set again since the request is kept
		if (spot == null || Math.floor(spot.x()) != IntegerArgumentType.getInteger(c, "x")
				|| Math.floor(spot.z()) != IntegerArgumentType.getInteger(c, "z")) return 0;
		theirs.remove(home);
		saveHomes();
		ServerPlayer p = c.getSource().getServer().getPlayerList().getPlayer(UUID.fromString(owner));
		if (p != null) say(p, "Your home " + home + " was deleted from the web map.");
		return 1;
	}

	private int listHomes(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		Map<String, Spot> mine = homesOf(p);
		say(p, mine.isEmpty() ? "No homes yet. Use /home set <name>." : "Your homes: " + String.join(", ", mine.keySet()));
		return 1;
	}

	private int goHome(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		String home = StringArgumentType.getString(c, "name");
		Spot spot = homesOf(p).get(home);
		if (spot == null) {
			say(p, "You have no home called " + home + ".");
			return 0;
		}
		start(p, () -> spot);
		return 1;
	}

	private int spawn(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		var data = c.getSource().getServer().overworld().getRespawnData();
		var pos = data.pos();
		Spot spot = new Spot(data.dimension().identifier().toString(), pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, data.yaw(), data.pitch());
		start(p, () -> spot);
		return 1;
	}

	private int goBack(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		Spot spot = back.get(p.getUUID());
		if (spot == null) {
			say(p, "Nowhere to go back to.");
			return 0;
		}
		start(p, () -> spot);
		return 1;
	}

	private void start(ServerPlayer p, Supplier<Spot> destination) {
		int wait = combatSeconds(p);
		if (wait > 0) {
			say(p, "You are in combat. Try again in " + wait + " seconds.");
			return;
		}
		warmups.put(p.getUUID(), new Warmup(p.level().getServer().getTickCount() + seconds(Time.WARMUP) * 20, destination));
		int warmup = seconds(Time.WARMUP);
		if (warmup > 0) say(p, "Teleporting in " + warmup + " seconds. Taking damage cancels it.");
	}

	private void tag(ServerPlayer p) {
		cancel(p);
		int lock = seconds(Time.COMBAT);
		if (lock == 0) return;
		if (combatSeconds(p) == 0) say(p, "You are in combat. No teleporting until " + lock + " seconds after the last hit.");
		combat.put(p.getUUID(), p.level().getServer().getTickCount() + lock * 20);
	}

	/** seconds of combat left, rounded up, or 0 */
	private int combatSeconds(ServerPlayer p) {
		int left = combat.getOrDefault(p.getUUID(), 0) - p.level().getServer().getTickCount();
		return left > 0 ? (left + 19) / 20 : 0;
	}

	private void cancel(ServerPlayer p) {
		if (warmups.remove(p.getUUID()) != null) say(p, "Teleport cancelled, you took damage.");
	}

	private void tick(MinecraftServer server) {
		int now = server.getTickCount();
		requests.removeIf(r -> r.expires() <= now);
		if (warmups.isEmpty()) return;
		var iterator = warmups.entrySet().iterator();
		while (iterator.hasNext()) {
			var entry = iterator.next();
			if (entry.getValue().at() > now) continue;
			iterator.remove();
			ServerPlayer p = server.getPlayerList().getPlayer(entry.getKey());
			if (p == null || !p.isAlive()) continue;
			Spot to = entry.getValue().destination().get();
			ServerLevel level = to == null ? null
				: server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(to.dimension())));
			if (level == null) {
				say(p, "Teleport failed, the destination is not available.");
				continue;
			}
			Spot from = Spot.of(p);
			p.stopRiding();
			if (p.teleportTo(level, to.x(), to.y(), to.z(), Set.of(), to.yaw(), to.pitch(), true)) {
				back.put(p.getUUID(), from);
			}
		}
	}

	private void loadHomes(MinecraftServer server) {
		homesFile = server.getWorldPath(LevelResource.ROOT).resolve("simple-tpa-homes.json");
		homes = new HashMap<>();
		if (!Files.exists(homesFile)) return;
		try {
			Map<String, Map<String, Spot>> read = new Gson().fromJson(Files.readString(homesFile),
				new TypeToken<HashMap<String, TreeMap<String, Spot>>>() {}.getType());
			if (read != null) homes = read;
		} catch (IOException | RuntimeException e) {
			LOGGER.error("Could not read {}, homes will not be saved until it is fixed", homesFile, e);
			homesFile = null;
		}
	}

	private void saveHomes() {
		if (homesFile == null) return;
		try {
			Files.writeString(homesFile, new Gson().toJson(homes));
		} catch (IOException e) {
			LOGGER.error("Could not save {}", homesFile, e);
		}
	}
}
