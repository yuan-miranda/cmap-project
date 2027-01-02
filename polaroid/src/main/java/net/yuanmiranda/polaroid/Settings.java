package net.yuanmiranda.polaroid;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import net.fabricmc.loader.api.FabricLoader;

/** The player's camera settings, kept in config/polaroid.properties. */
final class Settings {
	/** Photo sizes in pixels; every 128x128 is one map. */
	enum Size {
		SQUARE(128, 128), WIDE(256, 128), TALL(128, 256), LARGE(256, 256);

		final int width;
		final int height;

		Size(int width, int height) {
			this.width = width;
			this.height = height;
		}

		String label() {
			int maps = width / 128 * (height / 128);
			return width + "x" + height + " (" + maps + (maps == 1 ? " map)" : " maps)");
		}
	}

	enum Time { REAL, GAME, OFF }

	static final Float[] ZOOMS = { 1f, 1.5f, 2f, 3f, 4f };

	static Size size = Size.SQUARE;
	static float zoom = 1f;
	static Time time = Time.REAL;

	static String sizeLabel(Size value) {
		return value.width + "x" + value.height;
	}

	static String zoomLabel(float value) {
		return "Zoom " + (value == Math.floor(value) ? Integer.toString((int) value) : Float.toString(value)) + "x";
	}

	static String timeLabel(Time value) {
		return switch (value) {
			case REAL -> "Real time";
			case GAME -> "Game time";
			case OFF -> "No clock";
		};
	}

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("polaroid.properties");

	private Settings() {}

	static void load() {
		if (!Files.exists(FILE)) return;
		Properties saved = new Properties();
		try (var in = Files.newBufferedReader(FILE)) {
			saved.load(in);
			size = Size.valueOf(saved.getProperty("size", size.name()));
			time = Time.valueOf(saved.getProperty("time", time.name()));
			zoom = Math.max(1f, Math.min(4f, Float.parseFloat(saved.getProperty("zoom", "1"))));
		} catch (IOException | IllegalArgumentException e) {
			// a broken file just means the defaults
		}
	}

	static void save() {
		Properties saved = new Properties();
		saved.setProperty("size", size.name());
		saved.setProperty("time", time.name());
		saved.setProperty("zoom", Float.toString(zoom));
		try (var out = Files.newBufferedWriter(FILE)) {
			saved.store(out, "Polaroid camera");
		} catch (IOException e) {
			// not worth interrupting the game for
		}
	}
}
