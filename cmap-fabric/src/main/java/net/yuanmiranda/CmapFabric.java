package net.yuanmiranda;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.core.registries.BuiltInRegistries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class CmapFabric implements ModInitializer {
	public static final String MOD_ID = "cmap-fabric";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private static final String API_COORDINATES = "https://cmap-project.ddns.net/api/coordinates";

	private static final String API_INVENTORY = "https://cmap-project.ddns.net/api/inventory";
	private static final int SNAPSHOT_TICKS = 600; // 30 seconds

	private static final String API_HOMES = "https://cmap-project.ddns.net/api/homes";
	private static final int HOMES_TICKS = 200; // 10 seconds
	// the homes the server last accepted
	private volatile String lastHomes = "";

	private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
	private static final Gson GSON = new Gson();

	private final Map<UUID, Coordinates> lastKnownPlayerCoordinates = new HashMap<>();
	private JsonArray coordinateBuffer = new JsonArray();
	// last snapshot the server accepted, so unchanged inventories are not sent again
	private final Map<UUID, String> lastSnapshots = new ConcurrentHashMap<>();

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
		LOGGER.info("[CmapFabric] Production tracker initialized and listening.");

		// Runs each time a world starts, so every singleplayer world gets its own name
		ServerLifecycleEvents.SERVER_STARTING.register(server -> {
			boolean unset = configuredName.isBlank() || configuredName.equals("default");
			serverName = unset ? server.getWorldData().getLevelName() : configuredName;
			lastKnownPlayerCoordinates.clear();
			coordinateBuffer = new JsonArray();
			lastSnapshots.clear();
			lastHomes = "";
			LOGGER.info("[CmapFabric] Tracking as server '{}'.", serverName);
		});

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				trackPlayer(player);
				// spread over the interval by entity id, so players are not all sent on one tick
				if (Math.floorMod(server.getTickCount() + player.getId(), SNAPSHOT_TICKS) == 0) {
					sendSnapshot(player);
				}
			}

			if (server.getTickCount() % HOMES_TICKS == 0) {
				sendHomes(server);
			}

			if (server.getTickCount() % 40 == 0 && !coordinateBuffer.isEmpty()) {
				sendCoordinates();
			}
		});

		// the final state of a player who leaves
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> sendSnapshot(handler.getPlayer()));
	}

	/**
	 * Sends every /home saved by the Simple TPA mod, including homes set before this existed.
	 * The file only has player ids, so names come from the online players, usercache.json
	 * and the names remembered from earlier (usercache.json forgets players after a while).
	 */
	private void sendHomes(MinecraftServer server) {
		Path file = server.getWorldPath(LevelResource.ROOT).resolve("simple-tpa-homes.json");
		if (Files.notExists(file)) return;
		try {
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

	/** Sends a player's inventory, ender chest and main statistics. */
	private void sendSnapshot(ServerPlayer player) {
		try {
			DynamicOps<JsonElement> ops = player.registryAccess().createSerializationContext(JsonOps.INSTANCE);

			JsonArray inventory = new JsonArray();
			for (ItemStack stack : player.getInventory().getNonEquipmentItems()) {
				inventory.add(encode(stack, ops));
			}
			JsonArray worn = new JsonArray();
			for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST,
					EquipmentSlot.LEGS, EquipmentSlot.FEET, EquipmentSlot.OFFHAND}) {
				worn.add(encode(player.getItemBySlot(slot), ops));
			}
			JsonArray ender = new JsonArray();
			for (int i = 0; i < player.getEnderChestInventory().getContainerSize(); i++) {
				ender.add(encode(player.getEnderChestInventory().getItem(i), ops));
			}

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
			HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString())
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
		} catch (Exception e) {
			LOGGER.warn("[CmapFabric] Could not read inventory: {}", e.toString());
		}
	}

	private static JsonElement encode(ItemStack stack, DynamicOps<JsonElement> ops) {
		if (stack.isEmpty()) {
			return JsonNull.INSTANCE;
		}
		return ItemStack.CODEC.encodeStart(ops, stack).result().orElse(JsonNull.INSTANCE);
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