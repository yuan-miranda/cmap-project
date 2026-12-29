package net.yuanmiranda;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/** Turns chunks into the colors an in-game map would show, and into requests for the website. */
class WorldColors {
	private static final String API_WORLD = "https://cmap-project.ddns.net/api/world";

	/** A chunk on the website's map. */
	record Spot(String dimension, int x, int z) {}

	/** The blocks of one chunk; x and z are 0 to 15. */
	interface Blocks {
		BlockState get(int x, int y, int z);

		/** A height with nothing but air above it. */
		int top(int x, int z);
	}

	/** The dimension's name on the website, or its full id for one that has no map there. */
	static String dimension(ServerLevel level) {
		String id = level.dimension().identifier().toString();
		return switch (id) {
			case "minecraft:overworld" -> "overworld";
			case "minecraft:the_nether" -> "nether";
			case "minecraft:the_end" -> "the_end";
			default -> id;
		};
	}

	/** One color id per block, row by row. The chunk to the north shades the first row; it may be null. */
	static byte[] of(ServerLevel level, Blocks chunk, Blocks north) {
		byte[] colors = new byte[256];
		int[] surface = new int[2]; // height, depth of the water on it
		for (int x = 0; x < 16; x++) {
			findSurface(level, north == null ? chunk : north, x, north == null ? 0 : 15, surface);
			int previous = surface[0];
			for (int z = 0; z < 16; z++) {
				MapColor color = findSurface(level, chunk, x, z, surface);
				int checker = (x + z) & 1;
				MapColor.Brightness brightness;
				if (color == MapColor.WATER) {
					double depth = surface[1] * 0.1 + checker * 0.2;
					brightness = depth < 0.5 ? MapColor.Brightness.HIGH
							: depth > 0.9 ? MapColor.Brightness.LOW : MapColor.Brightness.NORMAL;
				} else {
					double slope = (surface[0] - previous) * 0.8 + (checker - 0.5) * 0.4;
					brightness = slope > 0.6 ? MapColor.Brightness.HIGH
							: slope < -0.6 ? MapColor.Brightness.LOW : MapColor.Brightness.NORMAL;
				}
				previous = surface[0];
				colors[z * 16 + x] = color == MapColor.NONE ? 0 : color.getPackedId(brightness);
			}
		}
		return colors;
	}

	/** The color seen from above at x, z of the chunk. Fills in its height and the depth of water there. */
	private static MapColor findSurface(ServerLevel level, Blocks chunk, int x, int z, int[] surface) {
		int bottom = level.getMinY();
		int y = chunk.top(x, z);
		if (level.dimensionType().hasCeiling()) {
			// under the Nether roof: go down to the first open space, then to its floor
			y = Math.min(y, bottom + level.dimensionType().logicalHeight() - 6);
			while (y > bottom && !chunk.get(x, y, z).isAir()) y--;
		}
		MapColor color = MapColor.NONE;
		for (; y >= bottom; y--) {
			color = chunk.get(x, y, z).getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
			if (color != MapColor.NONE) break;
		}
		surface[0] = y;
		surface[1] = 0;
		if (color == MapColor.WATER) {
			while (y > bottom && !chunk.get(x, y, z).getFluidState().isEmpty()) {
				y--;
				surface[1]++;
			}
		}
		return color;
	}

	/** The request that draws these chunks, all of one dimension, on the website. */
	static HttpRequest request(String serverName, String dimension, Map<Spot, byte[]> batch) {
		JsonArray chunks = new JsonArray();
		batch.forEach((spot, colors) -> {
			JsonArray chunk = new JsonArray();
			chunk.add(spot.x);
			chunk.add(spot.z);
			chunk.add(Base64.getEncoder().encodeToString(colors));
			chunks.add(chunk);
		});
		JsonObject body = new JsonObject();
		body.addProperty("server", serverName);
		body.addProperty("dimension", dimension);
		body.addProperty("palette", palette());
		body.add("chunks", chunks);
		return HttpRequest.newBuilder(URI.create(API_WORLD))
				.header("Content-Type", "application/json")
				.timeout(Duration.ofSeconds(30))
				.POST(HttpRequest.BodyPublishers.ofString(body.toString()))
				.build();
	}

	/** Red, green and blue of the 256 color ids, so the website needs no list of its own. */
	private static String palette() {
		byte[] rgb = new byte[768];
		for (int id = 4; id < 256; id++) { // 0-3 are "nothing there"
			int color = MapColor.getColorFromPackedId(id);
			rgb[id * 3] = (byte) (color >> 16);
			rgb[id * 3 + 1] = (byte) (color >> 8);
			rgb[id * 3 + 2] = (byte) color;
		}
		return Base64.getEncoder().encodeToString(rgb);
	}
}
