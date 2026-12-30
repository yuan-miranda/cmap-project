package net.yuanmiranda;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.storage.LevelResource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Sends the inventories of players who are not online, read from the files Minecraft saves for them.
 * Runs on a thread of its own, one player at a time, so the game does not wait for it.
 */
final class OfflineInventories {
	private static final Gson GSON = new Gson();
	private static final long PAUSE_MS = 100; // between two players, to go easy on both servers
	private static final List<String> WORN = List.of("head", "chest", "legs", "feet", "offhand");
	private static final AtomicBoolean RUNNING = new AtomicBoolean();

	private OfflineInventories() {
	}

	/**
	 * @param names  player id -> name
	 * @param online ids of the players online; the mod sends those itself
	 * @param all    also players whose file has not changed since it was last sent
	 * @param report gets one line about the result, on the server thread
	 * @return false if it is still busy with an earlier request
	 */
	static boolean send(MinecraftServer server, String serverName, String url, HttpClient http, JsonObject names,
			Set<UUID> online, boolean all, Consumer<String> report) {
		if (!RUNNING.compareAndSet(false, true)) return false;
		Thread thread = new Thread(() -> {
			String result;
			try {
				result = run(server, serverName, url, http, names, online, all);
			} catch (Exception e) {
				result = "Could not send the saved inventories: " + e;
			} finally {
				RUNNING.set(false);
			}
			if (all || !result.startsWith("Sent 0 ")) CmapFabric.LOGGER.info("[CmapFabric] {}", result);
			String line = result;
			server.execute(() -> report.accept(line));
		}, "cmap-offline-inventories");
		thread.setDaemon(true);
		thread.start();
		return true;
	}

	private static String run(MinecraftServer server, String serverName, String url, HttpClient http, JsonObject names,
			Set<UUID> online, boolean all) throws Exception {
		// server name -> player id -> when the file that was sent last had been saved
		Path sentFile = FabricLoader.getInstance().getConfigDir().resolve("cmap-inventories-sent.json");
		JsonObject sentAll = Files.exists(sentFile) ? GSON.fromJson(Files.readString(sentFile), JsonObject.class) : new JsonObject();
		if (!sentAll.has(serverName)) sentAll.add(serverName, new JsonObject());
		JsonObject sent = sentAll.getAsJsonObject(serverName);

		List<Path> files;
		try (Stream<Path> list = Files.list(server.getWorldPath(LevelResource.PLAYER_DATA_DIR))) {
			files = list.filter(file -> file.getFileName().toString().endsWith(".dat")).toList();
		}
		int done = 0, unchanged = 0, unnamed = 0, failed = 0;
		for (Path file : files) {
			if (!server.isRunning()) break;
			String id = file.getFileName().toString().replace(".dat", "");
			try {
				UUID uuid = UUID.fromString(id);
				long saved = Files.getLastModifiedTime(file).toMillis();
				if (!names.has(id)) {
					unnamed++;
					continue;
				}
				if (online.contains(uuid)) continue;
				if (!all && sent.has(id) && sent.get(id).getAsLong() == saved) {
					unchanged++;
					continue;
				}
				String payload = GSON.toJson(snapshot(server, serverName, names.get(id).getAsString(), id, file));
				if (online.contains(uuid)) continue; // joined while the file was read
				HttpRequest request = HttpRequest.newBuilder(URI.create(url))
						.timeout(Duration.ofSeconds(15))
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(payload))
						.build();
				int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
				if (status == 200) {
					sent.addProperty(id, saved);
					done++;
				} else {
					CmapFabric.LOGGER.warn("[CmapFabric] Saved inventory of {} not accepted: HTTP {}", names.get(id).getAsString(), status);
					failed++;
				}
			} catch (Exception e) {
				CmapFabric.LOGGER.warn("[CmapFabric] Could not send the saved inventory {}: {}", id, e.toString());
				if (++failed >= 20 && done == 0) break; // the site is down
			}
			Thread.sleep(PAUSE_MS);
		}
		Files.writeString(sentFile, GSON.toJson(sentAll));
		return "Sent " + done + " saved inventories, " + unchanged + " unchanged"
				+ (unnamed > 0 ? ", " + unnamed + " without a known name" : "")
				+ (failed > 0 ? ", " + failed + " failed" : "") + ".";
	}

	/** The same as CmapFabric sends for a player who is online. */
	private static JsonObject snapshot(MinecraftServer server, String serverName, String name, String id, Path file) throws Exception {
		CompoundTag data = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
		// saved by an older Minecraft: brought to today's format in memory, the file stays as it is
		data = DataFixTypes.PLAYER.updateToCurrentVersion(server.getFixerUpper(), data, NbtUtils.getDataVersion(data));

		JsonArray worn = new JsonArray();
		CompoundTag equipment = data.getCompoundOrEmpty("equipment");
		for (String slot : WORN) worn.add(item(equipment.getCompoundOrEmpty(slot)));

		JsonObject stats = new JsonObject();
		Path statsFile = server.getWorldPath(LevelResource.PLAYER_STATS_DIR).resolve(id + ".json");
		if (Files.exists(statsFile)) {
			JsonObject saved = GSON.fromJson(Files.readString(statsFile), JsonObject.class).getAsJsonObject("stats");
			JsonObject custom = saved.has("minecraft:custom") ? saved.getAsJsonObject("minecraft:custom") : new JsonObject();
			stats.addProperty("play_ticks", number(custom, "minecraft:play_time"));
			stats.addProperty("deaths", number(custom, "minecraft:deaths"));
			stats.addProperty("mob_kills", number(custom, "minecraft:mob_kills"));
			stats.addProperty("player_kills", number(custom, "minecraft:player_kills"));
			long mined = 0;
			if (saved.has("minecraft:mined")) {
				for (var block : saved.getAsJsonObject("minecraft:mined").entrySet()) mined += block.getValue().getAsLong();
			}
			stats.addProperty("mined", mined);
		}
		stats.addProperty("level", data.getIntOr("XpLevel", 0));

		JsonObject snapshot = new JsonObject();
		snapshot.addProperty("server", serverName);
		snapshot.addProperty("player_name", name);
		snapshot.add("inventory", slots(data, "Inventory", 36));
		snapshot.add("worn", worn);
		snapshot.add("ender", slots(data, "EnderItems", 27));
		snapshot.add("stats", stats);
		return snapshot;
	}

	private static long number(JsonObject stats, String key) {
		return stats.has(key) ? stats.get(key).getAsLong() : 0;
	}

	private static JsonArray slots(CompoundTag data, String list, int size) {
		JsonArray items = new JsonArray();
		for (int i = 0; i < size; i++) items.add(JsonNull.INSTANCE);
		data.getListOrEmpty(list).compoundStream().forEach(stack -> {
			int slot = stack.getByteOr("Slot", (byte) -1) & 255;
			if (slot < size) items.set(slot, item(stack));
		});
		return items;
	}

	/** What the site uses: which item, how many, and whether it is enchanted. */
	private static JsonElement item(CompoundTag stack) {
		String id = stack.getStringOr("id", "");
		if (id.isEmpty()) return JsonNull.INSTANCE;
		JsonObject item = new JsonObject();
		item.addProperty("id", id);
		item.addProperty("count", stack.getIntOr("count", 1));
		CompoundTag saved = stack.getCompoundOrEmpty("components");
		JsonObject components = new JsonObject();
		for (String key : List.of("minecraft:enchantments", "minecraft:stored_enchantments")) {
			CompoundTag enchantments = saved.getCompoundOrEmpty(key);
			if (enchantments.isEmpty()) continue;
			JsonObject levels = new JsonObject();
			for (String enchantment : enchantments.keySet()) levels.addProperty(enchantment, enchantments.getIntOr(enchantment, 1));
			components.add(key, levels);
		}
		if (!components.isEmpty()) item.add("components", components);
		return item;
	}
}
