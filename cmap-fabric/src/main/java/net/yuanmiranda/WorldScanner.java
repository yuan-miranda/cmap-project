package net.yuanmiranda;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.yuanmiranda.WorldColors.Spot;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the top-down world view up to date: sends the loaded chunks around players.
 * It never loads or generates a chunk. WorldBackfill sends the rest of the world once.
 */
class WorldScanner {
	private static final int RADIUS = 8; // chunks around each player
	private static final int QUEUE_TICKS = 100; // how often the chunks near players are collected
	private static final int RESCAN_TICKS = 1200; // a chunk is looked at again after a minute, to catch new builds
	private static final long MAX_NANOS_PER_TICK = 1_000_000; // stop after 1 of the 50 ms in a tick
	private static final int SEND_TICKS = 40;
	private static final int CHUNKS_PER_REQUEST = 256;

	private final HttpClient http;
	private final LinkedHashSet<Spot> queue = new LinkedHashSet<>();
	private final Map<Spot, Integer> lastScan = new HashMap<>();
	// hash of the colors last sent, so a chunk that looks the same is not sent again
	private final Map<Spot, Integer> sent = new ConcurrentHashMap<>();
	private final Map<Spot, byte[]> outgoing = new HashMap<>();
	private volatile boolean sending;

	WorldScanner(HttpClient http) {
		this.http = http;
	}

	void reset() {
		queue.clear();
		lastScan.clear();
		sent.clear();
		outgoing.clear();
		sending = false;
	}

	/** Whether the website already has this chunk as it is now, which is newer than the saved one. */
	boolean hasSent(Spot spot) {
		return sent.containsKey(spot);
	}

	/** Makes the next look at this chunk send it even if it did not change. */
	void forget(Spot spot) {
		sent.remove(spot);
	}

	void tick(MinecraftServer server, String serverName) {
		int now = server.getTickCount();
		if (now % QUEUE_TICKS == 0) collect(server, now);

		Map<String, ServerLevel> levels = new HashMap<>();
		for (ServerLevel level : server.getAllLevels()) levels.put(WorldColors.dimension(level), level);
		var next = queue.iterator();
		long start = System.nanoTime();
		while (next.hasNext() && System.nanoTime() - start < MAX_NANOS_PER_TICK) {
			Spot spot = next.next();
			next.remove();
			scan(levels.get(spot.dimension()), spot, now);
		}

		if (now % SEND_TICKS == 0 && !sending && !outgoing.isEmpty()) send(serverName);
	}

	private void collect(MinecraftServer server, int now) {
		lastScan.values().removeIf(tick -> now - tick >= RESCAN_TICKS);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			String dimension = WorldColors.dimension((ServerLevel) player.level());
			if (dimension.contains(":")) continue;
			int centerX = player.getBlockX() >> 4, centerZ = player.getBlockZ() >> 4;
			for (int dx = -RADIUS; dx <= RADIUS; dx++) {
				for (int dz = -RADIUS; dz <= RADIUS; dz++) {
					Spot spot = new Spot(dimension, centerX + dx, centerZ + dz);
					if (!lastScan.containsKey(spot)) queue.add(spot);
				}
			}
		}
	}

	private void scan(ServerLevel level, Spot spot, int now) {
		if (level == null) return;
		LevelChunk chunk = level.getChunkSource().getChunkNow(spot.x(), spot.z());
		if (chunk == null) return; // not loaded; it is queued again while a player is near
		// the row to the north gives the first row its shading; wait until it is there too
		LevelChunk north = level.getChunkSource().getChunkNow(spot.x(), spot.z() - 1);
		if (north == null) return;
		lastScan.put(spot, now);

		byte[] colors = WorldColors.of(level, new Loaded(chunk), new Loaded(north));
		Integer hash = Arrays.hashCode(colors);
		if (!hash.equals(sent.get(spot))) outgoing.put(spot, colors);
	}

	private record Loaded(LevelChunk chunk, BlockPos.MutableBlockPos pos) implements WorldColors.Blocks {
		Loaded(LevelChunk chunk) {
			this(chunk, new BlockPos.MutableBlockPos());
		}

		@Override
		public BlockState get(int x, int y, int z) {
			return chunk.getBlockState(pos.set(x, y, z)); // it only looks at the last 4 bits of x and z
		}

		@Override
		public int top(int x, int z) {
			return chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
		}
	}

	private void send(String serverName) {
		// one dimension at a time
		String dimension = outgoing.keySet().iterator().next().dimension();
		Map<Spot, byte[]> batch = new HashMap<>();
		for (Spot spot : List.copyOf(outgoing.keySet())) {
			if (batch.size() == CHUNKS_PER_REQUEST) break;
			if (spot.dimension().equals(dimension)) batch.put(spot, outgoing.remove(spot));
		}
		sending = true;
		http.sendAsync(WorldColors.request(serverName, dimension, batch), HttpResponse.BodyHandlers.ofString())
				.whenComplete((response, error) -> {
					sending = false;
					if (error == null && response.statusCode() == 200) {
						batch.forEach((spot, colors) -> sent.put(spot, Arrays.hashCode(colors)));
					} else { // looked at and sent again on the next rescan
						CmapFabric.LOGGER.warn("[CmapFabric] World view not accepted: {}",
								error == null ? "HTTP " + response.statusCode() : error.getMessage());
					}
				});
	}
}
