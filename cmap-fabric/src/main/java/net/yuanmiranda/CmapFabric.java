package net.yuanmiranda;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public class CmapFabric implements ModInitializer {
	public static final String MOD_ID = "cmap-fabric";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final String API_COORDINATES = "https://cmap-project.ddns.net/api/coordinates";

	private static final String API_INVENTORY = "https://cmap-project.ddns.net/api/inventory";
	private static final int SNAPSHOT_TICKS = 600; // 30 seconds, for the statistics
	private static final int ITEMS_TICKS = 20; // items that changed are sent within a second
	private static final int OFFLINE_TICKS = 6000; // 5 minutes

	private static final String API_HOMES = "https://cmap-project.ddns.net/api/homes";
	private static final int HOMES_TICKS = 200; // 10 seconds
	// the homes the server last accepted
	private volatile String lastHomes = "";

	// a home's owner is warned when another player comes this close to it
	private static final int ALERT_BLOCKS = 64;
	// the visitor must get this far away again before a new warning, so pacing the edge does not spam
	private static final int ALERT_RESET_BLOCKS = 70;
	// "owner home visitor" of every visit already warned about
	private final Set<String> alerted = new HashSet<>();
	private JsonObject savedHomes = new JsonObject();
	private long savedHomesModified;
	// owner id -> "player home" pairs they asked not to be warned about, kept in config/cmap-home-ignores.json
	private JsonObject ignored = new JsonObject();

	private static final List<EquipmentSlot> WORN = List.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST,
			EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.OFFHAND);

	private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
	private static final Gson GSON = new Gson();

	private final Map<UUID, Coordinates> lastKnownPlayerCoordinates = new HashMap<>();
	private JsonArray coordinateBuffer = new JsonArray();
	// last snapshot the server accepted, so unchanged inventories are not sent again
	private final Map<UUID, String> lastSnapshots = new ConcurrentHashMap<>();
	// what each player had when it was last looked at, and the items that were sent last
	private final Map<UUID, List<ItemStack>> lastItems = new HashMap<>();
	private final Map<UUID, String> lastSentItems = new HashMap<>();
	// inventories on their way to the site; the server waits for them before it closes
	private final Set<CompletableFuture<?>> sending = ConcurrentHashMap.newKeySet();
	// also read by the thread of OfflineInventories
	private final Set<UUID> online = ConcurrentHashMap.newKeySet();

	private String configuredName = ""; // from config/cmap.json; blank means use the world name
	private String serverName = "default";

	/** Reads config/cmap.json, creating it on first run. */
	private void loadConfig() {
		Path path = FabricLoader.getInstance().getConfigDir().resolve("cmap.json");
		try {
			if (Files.notExists(path)) {
				JsonObject defaults = new JsonObject();
				defaults.addProperty("server_name", configuredName);
				Files.writeString(path, GSON.toJson(defaults));
			}
			configuredName = GSON.fromJson(Files.readString(path), JsonObject.class).get("server_name").getAsString();
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read {}, using the world name: {}", path, e.getMessage());
		}
	}

	@Override
	public void onInitialize() {
		loadConfig();
		loadIgnored();
		registerCommands();
		LOGGER.info("[CmapFabric] Production tracker initialized and listening.");

		// Runs each time a world starts, so every singleplayer world gets its own name
		ServerLifecycleEvents.SERVER_STARTING.register(server -> {
			boolean unset = configuredName.isBlank() || configuredName.equals("default");
			serverName = unset ? server.getWorldData().getLevelName() : configuredName;
			lastKnownPlayerCoordinates.clear();
			coordinateBuffer = new JsonArray();
			lastSnapshots.clear();
			online.clear();
			lastItems.clear();
			lastSentItems.clear();
			lastHomes = "";
			alerted.clear();
			savedHomes = new JsonObject();
			savedHomesModified = 0;
			LOGGER.info("[CmapFabric] Tracking as server '{}'.", serverName);
		});

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				trackPlayer(player);
				// spread over the interval by entity id, so players are not all sent on one tick
				int tick = server.getTickCount() + player.getId();
				if (Math.floorMod(tick, SNAPSHOT_TICKS) == 0) {
					sendSnapshot(player, false);
				} else if (Math.floorMod(tick, ITEMS_TICKS) == 0 && itemsChanged(player)) {
					sendSnapshot(player, true);
				}
			}

			if (server.getTickCount() % 20 == 0) {
				warnHomeOwners(server);
			}

			if (server.getTickCount() % HOMES_TICKS == 0) {
				deleteRequestedHomes(server);
				sendHomes(server);
			}

			// catches what was missed: changed while offline, or not sent because the site or this server was down
			if (server.getTickCount() % OFFLINE_TICKS == 0) {
				sendOfflineInventories(server, false, line -> { });
			}

			if (server.getTickCount() % 40 == 0 && !coordinateBuffer.isEmpty()) {
				sendCoordinates();
			}
		});

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> online.add(handler.getPlayer().getUUID()));
		// the final state of a player who leaves
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			sendSnapshot(handler.getPlayer(), false);
			UUID uuid = handler.getPlayer().getUUID();
			online.remove(uuid);
			lastItems.remove(uuid);
			lastSentItems.remove(uuid);
		});

		// everyone was just disconnected; without this the program ends before their inventories are out
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			try {
				CompletableFuture.allOf(sending.toArray(new CompletableFuture[0])).get(5, TimeUnit.SECONDS);
			} catch (Exception e) {
				LOGGER.warn("[CmapFabric] Not every inventory was sent before closing, the rest goes out at the next start.");
			}
		});

		// players who were never online while this mod sent inventories, and what a crash kept from being sent
		ServerLifecycleEvents.SERVER_STARTED.register(server -> sendOfflineInventories(server, false, line -> { }));
	}

	private boolean sendOfflineInventories(MinecraftServer server, boolean all, Consumer<String> report) {
		try {
			return OfflineInventories.send(server, serverName, API_INVENTORY, HTTP_CLIENT, knownNames(server), online, all, report);
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read player names: {}", e.toString());
			return false;
		}
	}

	/** /cmap inventories: sends everyone's inventory again, online or not. */
	private int sendAllInventories(CommandSourceStack source) {
		MinecraftServer server = source.getServer();
		lastSnapshots.clear();
		server.getPlayerList().getPlayers().forEach(player -> sendSnapshot(player, false));
		boolean started = sendOfflineInventories(server, true, line -> source.sendSystemMessage(Component.literal(line)));
		source.sendSystemMessage(Component.literal(started ? "Sending everyone's inventory to the map..." : "Still busy with the last one, try again in a moment."));
		return started ? 1 : 0;
	}

	/**
	 * Player id -> name, from the online players, usercache.json and the names remembered
	 * from earlier (usercache.json forgets players after a while).
	 */
	private static JsonObject knownNames(MinecraftServer server) throws IOException {
		Path namesFile = FabricLoader.getInstance().getConfigDir().resolve("cmap-names.json");
		JsonObject names = Files.exists(namesFile)
				? GSON.fromJson(Files.readString(namesFile), JsonObject.class) : new JsonObject();
		String before = names.toString();
		Path cache = FabricLoader.getInstance().getGameDir().resolve("usercache.json");
		if (Files.exists(cache)) {
			for (JsonElement entry : GSON.fromJson(Files.readString(cache), JsonArray.class)) {
				JsonObject user = entry.getAsJsonObject();
				names.addProperty(user.get("uuid").getAsString(), user.get("name").getAsString());
			}
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			names.addProperty(player.getUUID().toString(), player.getName().getString());
		}
		if (!names.toString().equals(before)) Files.writeString(namesFile, GSON.toJson(names));
		return names;
	}

	/**
	 * Sends every /home saved by the Simple TPA mod, including homes set before this existed.
	 * The file only has player ids, so names come from knownNames.
	 */
	private void sendHomes(MinecraftServer server) {
		Path file = server.getWorldPath(LevelResource.ROOT).resolve("simple-tpa-homes.json");
		if (Files.notExists(file)) return;
		try {
			JsonObject names = knownNames(server);

			JsonArray homes = new JsonArray();
			for (var owner : GSON.fromJson(Files.readString(file), JsonObject.class).entrySet()) {
				if (!names.has(owner.getKey())) continue;
				for (var home : owner.getValue().getAsJsonObject().entrySet()) {
					JsonObject spot = home.getValue().getAsJsonObject();
					String dimension = spot.get("dimension").getAsString();
					JsonObject out = new JsonObject();
					out.addProperty("owner", names.get(owner.getKey()).getAsString());
					out.addProperty("name", home.getKey());
					out.addProperty("x", (int) Math.floor(spot.get("x").getAsDouble()));
					out.addProperty("z", (int) Math.floor(spot.get("z").getAsDouble()));
					out.addProperty("dimension", dimension.contains("nether") ? "nether"
							: dimension.contains("end") ? "the_end" : "overworld");
					homes.add(out);
				}
			}
			JsonObject body = new JsonObject();
			body.addProperty("server", serverName);
			body.add("homes", homes);
			String payload = GSON.toJson(body);
			if (payload.equals(lastHomes)) return;

			HttpRequest request = HttpRequest.newBuilder()
					.uri(URI.create(API_HOMES))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString())
					.thenAccept(response -> {
						if (response.statusCode() == 200) {
							lastHomes = payload;
						} else {
							LOGGER.warn("[CmapFabric] Homes not accepted: HTTP {}", response.statusCode());
						}
					})
					.exceptionally(e -> {
						LOGGER.error("[CmapFabric] Failed to send homes: {}", e.getMessage());
						return null;
					});
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read homes: {}", e.toString());
		}
	}

	/** Carries out the home deletions asked for on the web map, through Simple TPA's /removehome. */
	private void deleteRequestedHomes(MinecraftServer server) {
		if (server.getCommands().getDispatcher().getRoot().getChild("removehome") == null) return;
		String name = serverName;
		HttpRequest request = HttpRequest.newBuilder(URI.create(API_HOMES + "/deletions?server=" + name)).build();
		HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString())
				.thenAccept(response -> {
					if (response.statusCode() != 200) return;
					JsonArray asked = GSON.fromJson(response.body(), JsonArray.class);
					if (!asked.isEmpty()) server.execute(() -> deleteHomes(server, name, asked));
				})
				.exceptionally(e -> {
					LOGGER.warn("[CmapFabric] Could not check for home deletions: {}", e.getMessage());
					return null;
				});
	}

	private void deleteHomes(MinecraftServer server, String name, JsonArray asked) {
		try {
			Path namesFile = FabricLoader.getInstance().getConfigDir().resolve("cmap-names.json");
			JsonObject names = GSON.fromJson(Files.readString(namesFile), JsonObject.class);
			JsonArray done = new JsonArray();
			for (JsonElement element : asked) {
				JsonObject home = element.getAsJsonObject();
				for (var player : names.entrySet()) {
					if (!player.getValue().getAsString().equals(home.get("owner").getAsString())) continue;
					server.getCommands().getDispatcher().execute("removehome " + player.getKey() + " " + home.get("name").getAsString()
							+ " " + home.get("x").getAsInt() + " " + home.get("z").getAsInt(),
							server.createCommandSourceStack().withSuppressedOutput());
				}
				done.add(home.get("id").getAsInt());
			}
			JsonObject body = new JsonObject();
			body.addProperty("server", name);
			body.add("ids", done);
			HttpRequest request = HttpRequest.newBuilder(URI.create(API_HOMES + "/deletions/done"))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
					.build();
			HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.discarding());
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not delete homes: {}", e.toString());
		}
	}

	/** /home ignore|unignore <player> <home>, and /home ignored. Joins the /home of Simple TPA. The chat buttons run these. */
	private void registerCommands() {
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
			dispatcher.register(Commands.literal("cmap").requires(Commands.hasPermission(Commands.LEVEL_ADMINS))
				.then(Commands.literal("inventories").executes(c -> sendAllInventories(c.getSource())))));
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
			dispatcher.register(Commands.literal("home")
				.then(Commands.literal("ignore").then(Commands.argument("player", StringArgumentType.word())
					.suggests((c, b) -> SharedSuggestionProvider.suggest(c.getSource().getServer().getPlayerNames(), b))
					.then(Commands.argument("home", StringArgumentType.word())
						.suggests((c, b) -> SharedSuggestionProvider.suggest(homesOf(c.getSource().getPlayerOrException().getUUID()), b))
						.executes(c -> setIgnored(c.getSource().getPlayerOrException(), StringArgumentType.getString(c, "player"),
								StringArgumentType.getString(c, "home"), true)))))
				.then(Commands.literal("unignore").then(Commands.argument("player", StringArgumentType.word())
					.suggests((c, b) -> SharedSuggestionProvider.suggest(ignoredBy(c.getSource().getPlayerOrException().getUUID())
							.stream().map(pair -> pair.split(" ")[0]).distinct(), b))
					.then(Commands.argument("home", StringArgumentType.word())
						.suggests((c, b) -> SharedSuggestionProvider.suggest(homesOf(c.getSource().getPlayerOrException().getUUID()), b))
						.executes(c -> setIgnored(c.getSource().getPlayerOrException(), StringArgumentType.getString(c, "player"),
								StringArgumentType.getString(c, "home"), false)))))
				.then(Commands.literal("ignored").executes(c -> listIgnored(c.getSource().getPlayerOrException())))));
	}

	/** The names of this player's saved homes. */
	private Set<String> homesOf(UUID owner) {
		JsonObject homes = savedHomes.getAsJsonObject(owner.toString());
		return homes == null ? Set.of() : homes.keySet();
	}

	/** What this player ignores, as "player home" with the player name in lower case. */
	private List<String> ignoredBy(UUID owner) {
		List<String> names = new ArrayList<>();
		JsonArray saved = ignored.getAsJsonArray(owner.toString());
		if (saved != null) saved.forEach(name -> names.add(name.getAsString()));
		return names;
	}

	private static String ignoreKey(String player, String home) {
		return player.toLowerCase(Locale.ROOT) + " " + home;
	}

	private int setIgnored(ServerPlayer owner, String player, String home, boolean ignore) {
		List<String> pairs = ignoredBy(owner.getUUID());
		String pair = ignoreKey(player, home);
		pairs.remove(pair);
		if (ignore) pairs.add(pair);
		ignored.add(owner.getUUID().toString(), GSON.toJsonTree(pairs));
		try {
			Files.writeString(ignoredFile(), GSON.toJson(ignored));
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not save ignored players: {}", e.toString());
		}
		owner.sendSystemMessage(Component.literal((ignore ? "Ignoring " : "Warning you again about ") + player
						+ " at your home " + home + ". ")
				.append(button(ignore ? "Unignore" : "Ignore", ignore ? "unignore" : "ignore", player, home)));
		return 1;
	}

	private int listIgnored(ServerPlayer owner) {
		List<String> pairs = ignoredBy(owner.getUUID());
		if (pairs.isEmpty()) {
			owner.sendSystemMessage(Component.literal("You are not ignoring anyone."));
		}
		for (String pair : pairs) {
			String[] parts = pair.split(" ", 2);
			if (parts.length < 2) continue;
			owner.sendSystemMessage(Component.literal(parts[0] + " at " + parts[1] + " ")
					.append(button("Unignore", "unignore", parts[0], parts[1])));
		}
		return 1;
	}

	/** A pressable [label] in chat. */
	private static Component button(String label, String action, String player, String home) {
		String command = "/home " + action + " " + player + " " + home;
		return Component.literal("[" + label + "]").withStyle(style -> style
				.withColor(ChatFormatting.YELLOW)
				.withBold(false)
				.withClickEvent(new ClickEvent.RunCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
	}

	private static Path ignoredFile() {
		return FabricLoader.getInstance().getConfigDir().resolve("cmap-home-ignores.json");
	}

	private void loadIgnored() {
		try {
			// the first version ignored a player at every home, so its file is dropped
			Files.deleteIfExists(ignoredFile().resolveSibling("cmap-ignored.json"));
			if (Files.exists(ignoredFile())) ignored = GSON.fromJson(Files.readString(ignoredFile()), JsonObject.class);
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read ignored players: {}", e.toString());
		}
	}

	/** Ids of the players in the owner's clan, from the clan mod's file. Empty without that mod. */
	private static Set<String> clanmates(MinecraftServer server, String owner) {
		Path file = server.getWorldPath(LevelResource.ROOT).resolve("clans.json");
		if (Files.notExists(file)) return Set.of();
		try {
			for (JsonElement clan : GSON.fromJson(Files.readString(file), JsonObject.class).getAsJsonArray("clans")) {
				JsonObject members = clan.getAsJsonObject().getAsJsonObject("members");
				if (members.has(owner)) return members.keySet();
			}
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read clans: {}", e.toString());
		}
		return Set.of();
	}

	/** Tells online players, in bold red, when someone else comes near one of their homes. */
	private void warnHomeOwners(MinecraftServer server) {
		Path file = server.getWorldPath(LevelResource.ROOT).resolve("simple-tpa-homes.json");
		if (Files.notExists(file)) return;
		try {
			long modified = Files.getLastModifiedTime(file).toMillis();
			if (modified != savedHomesModified) {
				savedHomes = GSON.fromJson(Files.readString(file), JsonObject.class);
				savedHomesModified = modified;
			}
			Set<String> stillNear = new HashSet<>();
			for (var owned : savedHomes.entrySet()) {
				ServerPlayer owner = server.getPlayerList().getPlayer(UUID.fromString(owned.getKey()));
				if (owner == null) continue;
				List<String> skipped = ignoredBy(owner.getUUID());
				Set<String> clanmates = clanmates(server, owner.getStringUUID());
				for (var home : owned.getValue().getAsJsonObject().entrySet()) {
					JsonObject spot = home.getValue().getAsJsonObject();
					String dimension = spot.get("dimension").getAsString();
					double x = spot.get("x").getAsDouble();
					double z = spot.get("z").getAsDouble();
					for (ServerPlayer visitor : server.getPlayerList().getPlayers()) {
						if (visitor == owner || !visitor.level().dimension().identifier().toString().equals(dimension)) continue;
						if (skipped.contains(ignoreKey(visitor.getName().getString(), home.getKey()))) continue;
						if (clanmates.contains(visitor.getStringUUID())) continue;
						// spectators, creative players and admins are not a threat to a base
						if (visitor.isSpectator() || visitor.isCreative() || server.getPlayerList().isOp(visitor.nameAndId())) continue;
						// flat distance, so digging under or flying over a base counts too
						double distance = Math.hypot(visitor.getX() - x, visitor.getZ() - z);
						String visit = owned.getKey() + " " + home.getKey() + " " + visitor.getUUID();
						if (distance <= ALERT_BLOCKS) {
							stillNear.add(visit);
							if (!alerted.contains(visit)) {
								owner.sendSystemMessage(Component.literal(visitor.getName().getString() + " is in proximity of your \"" + home.getKey() + "\" ")
										.withStyle(ChatFormatting.RED, ChatFormatting.BOLD)
										.append(button("Ignore", "ignore", visitor.getName().getString(), home.getKey())));
							}
						} else if (distance <= ALERT_RESET_BLOCKS && alerted.contains(visit)) {
							stillNear.add(visit);
						}
					}
				}
			}
			alerted.clear();
			alerted.addAll(stillNear);
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not check homes: {}", e.toString());
		}
	}

	/** Whether anything in the inventory, worn or in the ender chest is different from the last look. */
	private boolean itemsChanged(ServerPlayer player) {
		List<ItemStack> now = new ArrayList<>(player.getInventory().getNonEquipmentItems());
		for (EquipmentSlot slot : WORN) now.add(player.getItemBySlot(slot));
		for (int i = 0; i < player.getEnderChestInventory().getContainerSize(); i++) {
			now.add(player.getEnderChestInventory().getItem(i));
		}
		List<ItemStack> before = lastItems.get(player.getUUID());
		boolean same = before != null && before.size() == now.size();
		for (int i = 0; same && i < now.size(); i++) {
			same = ItemStack.matches(before.get(i), now.get(i));
		}
		if (!same) lastItems.put(player.getUUID(), now.stream().map(ItemStack::copy).toList());
		return !same;
	}

	/**
	 * Sends a player's inventory, ender chest and main statistics.
	 * With onlyItems, not if the site would show the same items, as when a tool only lost durability.
	 */
	private void sendSnapshot(ServerPlayer player, boolean onlyItems) {
		try {
			JsonArray inventory = new JsonArray();
			for (ItemStack stack : player.getInventory().getNonEquipmentItems()) {
				inventory.add(encode(stack));
			}
			JsonArray worn = new JsonArray();
			for (EquipmentSlot slot : WORN) {
				worn.add(encode(player.getItemBySlot(slot)));
			}
			JsonArray ender = new JsonArray();
			for (int i = 0; i < player.getEnderChestInventory().getContainerSize(); i++) {
				ender.add(encode(player.getEnderChestInventory().getItem(i)));
			}
			String items = inventory + "|" + worn + "|" + ender;
			if (items.equals(lastSentItems.put(player.getUUID(), items)) && onlyItems) return;

			long mined = 0;
			for (Block block : BuiltInRegistries.BLOCK) {
				mined += player.getStats().getValue(Stats.BLOCK_MINED.get(block));
			}
			JsonObject stats = new JsonObject();
			stats.addProperty("play_ticks", player.getStats().getValue(Stats.CUSTOM.get(Stats.PLAY_TIME)));
			stats.addProperty("deaths", player.getStats().getValue(Stats.CUSTOM.get(Stats.DEATHS)));
			stats.addProperty("mob_kills", player.getStats().getValue(Stats.CUSTOM.get(Stats.MOB_KILLS)));
			stats.addProperty("player_kills", player.getStats().getValue(Stats.CUSTOM.get(Stats.PLAYER_KILLS)));
			stats.addProperty("mined", mined);
			stats.addProperty("level", player.experienceLevel);

			JsonObject snapshot = new JsonObject();
			snapshot.addProperty("server", serverName);
			snapshot.addProperty("player_name", player.getName().getString());
			snapshot.add("inventory", inventory);
			snapshot.add("worn", worn);
			snapshot.add("ender", ender);
			snapshot.add("stats", stats);

			String payload = GSON.toJson(snapshot);
			UUID uuid = player.getUUID();
			if (payload.equals(lastSnapshots.get(uuid))) {
				return;
			}

			HttpRequest request = HttpRequest.newBuilder()
					.uri(URI.create(API_INVENTORY))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(payload))
					.build();
			CompletableFuture<Void> sent = HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString())
					.thenAccept(response -> {
						if (response.statusCode() == 200) {
							lastSnapshots.put(uuid, payload);
						} else {
							LOGGER.warn("[CmapFabric] Inventory not accepted: HTTP {}", response.statusCode());
						}
					})
					.exceptionally(e -> {
						LOGGER.error("[CmapFabric] Failed to send inventory: {}", e.getMessage());
						return null;
					});
			sending.add(sent);
			sent.whenComplete((done, error) -> sending.remove(sent));
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read inventory: {}", e.toString());
		}
	}

	/** What the site shows of an item: which one, how many, and its enchantments. */
	private static JsonElement encode(ItemStack stack) {
		if (stack.isEmpty()) {
			return JsonNull.INSTANCE;
		}
		JsonObject item = new JsonObject();
		item.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		item.addProperty("count", stack.getCount());
		JsonObject components = new JsonObject();
		addEnchantments(components, "minecraft:enchantments", stack.get(DataComponents.ENCHANTMENTS));
		addEnchantments(components, "minecraft:stored_enchantments", stack.get(DataComponents.STORED_ENCHANTMENTS));
		if (!components.isEmpty()) item.add("components", components);
		return item;
	}

	private static void addEnchantments(JsonObject components, String key, ItemEnchantments enchantments) {
		if (enchantments == null || enchantments.isEmpty()) return;
		JsonObject levels = new JsonObject();
		for (var enchantment : enchantments.entrySet()) levels.addProperty(enchantment.getKey().getRegisteredName(), enchantment.getIntValue());
		components.add(key, levels);
	}

	private void trackPlayer(ServerPlayer player) {
		UUID uuid = player.getUUID();
		int x = player.getBlockX();
		int z = player.getBlockZ();

		String rawDimension = player.level().dimension().identifier().getPath();
		String dimension = rawDimension.contains("nether") ? "nether"
				: rawDimension.contains("end") ? "the_end"
				  : "overworld";

		Coordinates lastKnown = lastKnownPlayerCoordinates.get(uuid);

		if (lastKnown == null || lastKnown.x != x || lastKnown.z != z || !lastKnown.dimension.equals(dimension)) {
			lastKnownPlayerCoordinates.put(uuid, new Coordinates(x, z, dimension));

			JsonObject update = new JsonObject();
			update.addProperty("server", serverName);
			update.addProperty("player_name", player.getName().getString());
			update.addProperty("x", x);
			update.addProperty("z", z);
			update.addProperty("dimension", dimension);
			update.addProperty("timestamp", System.currentTimeMillis() / 1000L);

			coordinateBuffer.add(update);
		}
	}

	private void sendCoordinates() {
		String jsonPayload = GSON.toJson(coordinateBuffer);
		coordinateBuffer = new JsonArray();

		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create(API_COORDINATES))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
				.build();

		HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString())
				.thenAccept(response -> {
					if (response.statusCode() != 200) {
						LOGGER.warn("[CmapFabric] VPS connection issue: HTTP {}", response.statusCode());
					}
				})
				.exceptionally(e -> {
					LOGGER.error("[CmapFabric] Failed to reach VPS: {}", e.getMessage());
					return null;
				});
	}

	private static class Coordinates {
		int x, z;
		String dimension;

		Coordinates(int x, int z, String dimension) {
			this.x = x;
			this.z = z;
			this.dimension = dimension;
		}
	}
}