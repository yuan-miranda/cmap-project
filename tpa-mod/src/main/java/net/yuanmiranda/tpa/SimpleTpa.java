package net.yuanmiranda.tpa;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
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
	private static final int WARMUP_TICKS = 4 * 20;
	private static final int REQUEST_TICKS = 60 * 20;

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
	private Map<String, Map<String, Spot>> homes = new HashMap<>();
	private Path homesFile;

	@Override
	public void onInitialize() {
		ServerLifecycleEvents.SERVER_STARTED.register(this::loadHomes);
		// after every command tree is complete, so no other mod can add to our /spawn afterwards
		ServerLifecycleEvents.SERVER_STARTED.register(this::claimSpawn);
		ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resources, success) -> claimSpawn(server));
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			requests.clear();
			warmups.clear();
			back.clear();
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			UUID id = handler.getPlayer().getUUID();
			warmups.remove(id);
			requests.removeIf(r -> r.from().equals(id) || r.to().equals(id));
		});
		ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
			if (!blocked && entity instanceof ServerPlayer p) cancel(p);
		});
		ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
			if (entity instanceof ServerPlayer p) {
				cancel(p);
			}
		});
		ServerTickEvents.END_SERVER_TICK.register(this::tick);
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
			dispatcher.register(literal("tpa").then(playerArg().executes(c -> request(c, false))));
			dispatcher.register(literal("tpahere").then(playerArg().executes(c -> request(c, true))));
			dispatcher.register(literal("accept")
				.executes(c -> accept(c, null))
				.then(playerArg().executes(c -> accept(c, StringArgumentType.getString(c, "name")))));
			dispatcher.register(literal("tpacancel").executes(this::cancelRequests));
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
		});
	}

	/**
	 * Carpet has its own /spawn for operators. Brigadier merges commands with the same name and keeps only the first
	 * one's permission check, which let every player run Carpet's subcommands. So replace the merged command.
	 */
	private void claimSpawn(MinecraftServer server) {
		CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
		try {
			for (String field : new String[] {"children", "literals"}) {
				var declared = CommandNode.class.getDeclaredField(field);
				declared.setAccessible(true);
				((Map<?, ?>) declared.get(dispatcher.getRoot())).remove("spawn");
			}
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Could not replace /spawn", e);
		}
		dispatcher.register(literal("spawn").executes(this::spawn));
		server.getPlayerList().getPlayers().forEach(server.getCommands()::sendCommands);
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
		requests.add(new Request(from.getUUID(), to.getUUID(), here, server.getTickCount() + REQUEST_TICKS));
		from.sendSystemMessage(Component.literal("Request sent to " + name(to) + ". ")
			.append(button("Cancel", "/tpacancel", ChatFormatting.RED)));
		// the text keeps the command for Bedrock players, who cannot press buttons
		to.sendSystemMessage(Component.literal(name(from) + (here ? " wants you to teleport to them." : " wants to teleport to you.")
				+ " Type /accept " + name(from) + " within 60 seconds. ")
			.append(button("Accept", "/accept " + name(from), ChatFormatting.GREEN)));
		return 1;
	}

	private int accept(CommandContext<CommandSourceStack> c, String wanted) throws CommandSyntaxException {
		ServerPlayer to = c.getSource().getPlayerOrException();
		MinecraftServer server = c.getSource().getServer();
		for (Request r : requests) {
			if (!r.to().equals(to.getUUID()) || r.expires() <= server.getTickCount()) continue;
			ServerPlayer from = server.getPlayerList().getPlayer(r.from());
			if (from == null || (wanted != null && !name(from).equalsIgnoreCase(wanted))) continue;
			requests.remove(r);
			ServerPlayer mover = r.here() ? to : from;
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

	private int cancelRequests(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		boolean removed = requests.removeIf(r -> r.from().equals(p.getUUID()));
		say(p, removed ? "Request cancelled." : "You have no pending request.");
		return removed ? 1 : 0;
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
		warmups.put(p.getUUID(), new Warmup(p.level().getServer().getTickCount() + WARMUP_TICKS, destination));
		say(p, "Teleporting in 4 seconds. Taking damage cancels it.");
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
