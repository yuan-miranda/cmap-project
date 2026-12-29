package net.yuanmiranda;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.storage.LevelResource;
import net.yuanmiranda.WorldColors.Spot;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * /cmap scan: draws every chunk saved in the world files on the website, region by region from 0, 0 outward.
 * It reads the saved chunks on its own thread and never loads them into the game. Finished regions are
 * remembered in config/cmap-scan.json, so it carries on after a pause or a restart.
 */
class WorldBackfill {
	private static final Pattern REGION_FILE = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
	private static final int CHUNKS_PER_REQUEST = 256;
	private static final long BUSY_TICK_NANOS = 40_000_000; // wait while ticks take longer than this
	private static final Gson GSON = new Gson();

	private record Region(ServerLevel level, String dimension, int x, int z, Path file) {
		String key() {
			return dimension + " " + x + " " + z;
		}
	}

	private final HttpClient http;
	private final WorldScanner scanner;
	private Thread thread;
	private volatile boolean stop;
	private volatile int total, finished;
	private volatile String state = "not started";

	WorldBackfill(HttpClient http, WorldScanner scanner) {
		this.http = http;
		this.scanner = scanner;
	}

	/** Carries on after a restart, if a scan was running. */
	void resume(MinecraftServer server, String serverName) {
		JsonObject saved = read(serverName);
		if (saved.get("running").getAsBoolean()) start(server, serverName);
	}

	int startCommand(CommandSourceStack source, String serverName) {
		if (running()) {
			source.sendSuccess(() -> Component.literal("The map scan is already running. " + status()), false);
			return 0;
		}
		start(source.getServer(), serverName);
		source.sendSuccess(() -> Component.literal("Scanning the saved world for the map. See /cmap scan status, stop with /cmap scan pause."), true);
		return 1;
	}

	int pauseCommand(CommandSourceStack source, String serverName) {
		if (!running()) {
			source.sendSuccess(() -> Component.literal("The map scan is not running."), false);
			return 0;
		}
		halt();
		state = "paused";
		write(serverName, doneRegions(serverName), false);
		source.sendSuccess(() -> Component.literal("Map scan paused. /cmap scan continues it."), true);
		return 1;
	}

	int statusCommand(CommandSourceStack source) {
		source.sendSuccess(() -> Component.literal(status()), false);
		return 1;
	}

	private String status() {
		return "Map scan: " + state + (total == 0 ? "." : ", " + finished + " of " + total + " regions done.");
	}

	private boolean running() {
		return thread != null && thread.isAlive();
	}

	/** Stops the thread and waits for it, so it is not reading when the world closes. */
	void halt() {
		if (!running()) return;
		stop = true;
		thread.interrupt();
		try {
			thread.join(10_000);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void start(MinecraftServer server, String serverName) {
		stop = false;
		total = finished = 0;
		state = "running";
		thread = new Thread(() -> {
			try {
				run(server, serverName);
			} catch (InterruptedException e) {
				// paused, or the server is stopping
			} catch (Exception e) {
				if (stop) return;
				state = "stopped by an error, see the log";
				CmapFabric.LOGGER.error("[CmapFabric] The map scan stopped", e);
			}
		}, "cmap-scan");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY);
		thread.start();
	}

	private void run(MinecraftServer server, String serverName) throws Exception {
		Set<String> done = doneRegions(serverName);
		write(serverName, done, true);
		List<Region> regions = regions(server);
		total = regions.size();
		finished = (int) regions.stream().filter(region -> done.contains(region.key())).count();
		CmapFabric.LOGGER.info("[CmapFabric] Map scan: {} regions, {} already done.", total, finished);
		for (Region region : regions) {
			if (done.contains(region.key())) continue;
			scan(server, serverName, region);
			done.add(region.key());
			finished++;
			write(serverName, done, true);
			if (finished % 50 == 0) CmapFabric.LOGGER.info("[CmapFabric] {}", status());
		}
		write(serverName, Set.of(), false); // the next /cmap scan does everything again
		state = "finished";
		CmapFabric.LOGGER.info("[CmapFabric] {}", status());
	}

	private static List<Region> regions(MinecraftServer server) throws IOException {
		List<Region> regions = new ArrayList<>();
		Path root = server.getWorldPath(LevelResource.ROOT);
		for (ServerLevel level : server.getAllLevels()) {
			String dimension = WorldColors.dimension(level);
			if (dimension.contains(":")) continue;
			Path folder = root.resolve("dimensions/minecraft/" + level.dimension().identifier().getPath() + "/region");
			if (!Files.isDirectory(folder)) continue;
			try (Stream<Path> files = Files.list(folder)) {
				files.forEach(file -> {
					Matcher name = REGION_FILE.matcher(file.getFileName().toString());
					if (name.matches()) regions.add(new Region(level, dimension,
							Integer.parseInt(name.group(1)), Integer.parseInt(name.group(2)), file));
				});
			}
		}
		regions.sort(Comparator.comparingDouble(region -> Math.hypot(region.x + 0.5, region.z + 0.5)));
		return regions;
	}

	private void scan(MinecraftServer server, String serverName, Region region) throws Exception {
		boolean[] exists = new boolean[1024];
		if (Files.size(region.file) < 4096) return; // empty
		try (DataInputStream header = new DataInputStream(new BufferedInputStream(Files.newInputStream(region.file)))) {
			for (int i = 0; i < 1024; i++) exists[i] = header.readInt() != 0; // where each chunk is in the file
		}

		Map<Spot, byte[]> batch = new HashMap<>();
		for (int dx = 0; dx < 32; dx++) {
			Saved north = null;
			boolean hasNorth = false; // whether north was read, as it may not exist
			for (int dz = 0; dz < 32; dz++) {
				if (!exists[dz * 32 + dx]) {
					north = null;
					hasNorth = dz > 0;
					continue;
				}
				waitForTurn(server);
				long start = System.nanoTime();
				Spot spot = new Spot(region.dimension, region.x * 32 + dx, region.z * 32 + dz);
				if (!hasNorth) north = load(region.level, spot.x(), spot.z() - 1);
				Saved chunk = load(region.level, spot.x(), spot.z());
				if (chunk != null) batch.put(spot, WorldColors.of(region.level, chunk, north));
				north = chunk;
				hasNorth = true;
				// rest as long as it worked, to leave the processor and disk to the game
				Thread.sleep(Math.max(1, (System.nanoTime() - start) / 1_000_000));
				if (batch.size() == CHUNKS_PER_REQUEST) send(serverName, region.dimension, batch);
			}
		}
		send(serverName, region.dimension, batch);
	}

	private void waitForTurn(MinecraftServer server) throws InterruptedException {
		if (stop) throw new InterruptedException();
		while (server.getAverageTickTimeNanos() > BUSY_TICK_NANOS) Thread.sleep(500);
	}

	/** The saved chunk, or null if there is none or it is not fully generated. */
	private static Saved load(ServerLevel level, int x, int z) {
		try {
			SimpleRegionStorage storage = level.getChunkSource().chunkMap;
			CompoundTag tag = storage.read(new ChunkPos(x, z)).join().orElse(null);
			if (tag == null) return null;
			tag = storage.upgradeChunkTag(tag, -1);
			if (SerializableChunkData.getChunkStatusFromTag(tag) != ChunkStatus.FULL) return null;
			SerializableChunkData data = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
			if (data == null) return null;
			LevelChunkSection[] sections = new LevelChunkSection[level.getSectionsCount()];
			int top = level.getMinY();
			for (var section : data.sectionData()) {
				int index = section.y() - level.getMinSectionY();
				if (section.chunkSection() == null || section.chunkSection().hasOnlyAir() || index < 0 || index >= sections.length) continue;
				sections[index] = section.chunkSection();
				top = Math.max(top, section.y() * 16 + 15);
			}
			return new Saved(sections, level.getMinY(), top);
		} catch (Exception e) {
			CmapFabric.LOGGER.warn("[CmapFabric] Map scan skipped chunk {}, {}: {}", x, z, e.toString());
			return null;
		}
	}

	/** A chunk as read from the world files. */
	private record Saved(LevelChunkSection[] sections, int bottom, int top) implements WorldColors.Blocks {
		@Override
		public BlockState get(int x, int y, int z) {
			LevelChunkSection section = sections[(y - bottom) >> 4];
			return section == null ? Blocks.AIR.defaultBlockState() : section.getBlockState(x, y & 15, z);
		}

		@Override
		public int top(int x, int z) {
			return top;
		}
	}

	/** Sends the batch and empties it. Keeps trying while the website is down. */
	private void send(String serverName, String dimension, Map<Spot, byte[]> batch) throws InterruptedException {
		batch.keySet().removeIf(scanner::hasSent); // a player is there, so the website has a newer picture
		while (!batch.isEmpty()) {
			if (stop) throw new InterruptedException();
			String problem;
			try {
				int status = http.send(WorldColors.request(serverName, dimension, batch), HttpResponse.BodyHandlers.discarding()).statusCode();
				if (status == 200) {
					batch.keySet().forEach(scanner::forget); // in case a newer one was sent at the same moment
					batch.clear();
					state = "running";
					return;
				}
				problem = "HTTP " + status;
			} catch (IOException e) {
				problem = e.toString();
			}
			if (state.equals("running")) CmapFabric.LOGGER.warn("[CmapFabric] Map scan is waiting for the website: {}", problem);
			state = "waiting for the website";
			Thread.sleep(30_000);
		}
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("cmap-scan.json");
	}

	private static JsonObject read(String serverName) {
		try {
			if (Files.exists(file())) {
				JsonObject saved = GSON.fromJson(Files.readString(file()), JsonObject.class);
				if (saved.get("server").getAsString().equals(serverName) && saved.has("running") && saved.has("done")) return saved;
			}
		} catch (Exception e) {
			CmapFabric.LOGGER.warn("[CmapFabric] Could not read the map scan's progress: {}", e.toString());
		}
		JsonObject fresh = new JsonObject();
		fresh.addProperty("server", serverName);
		fresh.addProperty("running", false);
		fresh.add("done", new JsonArray());
		return fresh;
	}

	private static Set<String> doneRegions(String serverName) {
		Set<String> done = new HashSet<>();
		read(serverName).getAsJsonArray("done").forEach(key -> done.add(key.getAsString()));
		return done;
	}

	private static void write(String serverName, Set<String> done, boolean running) {
		JsonObject saved = new JsonObject();
		saved.addProperty("server", serverName);
		saved.addProperty("running", running);
		saved.add("done", GSON.toJsonTree(done));
		try {
			Files.writeString(file(), GSON.toJson(saved));
		} catch (IOException e) {
			CmapFabric.LOGGER.warn("[CmapFabric] Could not save the map scan's progress: {}", e.toString());
		}
	}
}
