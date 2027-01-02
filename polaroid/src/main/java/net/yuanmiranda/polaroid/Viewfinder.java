package net.yuanmiranda.polaroid;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Shown while looking through the camera: an instant-photo border around what will be printed. */
final class Viewfinder {
	private static final int PAPER = 0xFFF6F2E9;
	private static final int SHADOW = 0x50000000;
	private static final int INK = 0xFF3A3440;
	private static final int BORDER = 5;
	static final int CHIN = 14;
	private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

	private Viewfinder() {}

	static void draw(GuiGraphicsExtractor graphics, DeltaTracker delta) {
		Minecraft minecraft = Minecraft.getInstance();
		Player player = minecraft.player;
		if (player == null || !minecraft.options.getCameraType().isFirstPerson()
				|| !Aim.holdingCamera(player) || Aim.progress() < 1) return;

		Frame frame = Frame.of(graphics.guiWidth(), graphics.guiHeight(), Settings.size);
		int left = frame.left();
		int top = frame.top();
		int right = left + frame.width();
		int bottom = top + frame.height();

		// the white card, drawn around the picture so the middle stays clear
		graphics.fill(left - BORDER + 3, bottom + CHIN, right + BORDER + 3, bottom + CHIN + 3, SHADOW);
		graphics.fill(right + BORDER, top - BORDER + 3, right + BORDER + 3, bottom + CHIN, SHADOW);
		graphics.fill(left - BORDER, top - BORDER, right + BORDER, top, PAPER);
		graphics.fill(left - BORDER, bottom, right + BORDER, bottom + CHIN, PAPER);
		graphics.fill(left - BORDER, top, left, bottom, PAPER);
		graphics.fill(right, top, right + BORDER, bottom, PAPER);

		String time = clock(minecraft);
		if (time != null) graphics.text(minecraft.font, time, left + 6, top + 6, 0xFFFFFFFF, true);

		String film = "";
		if (!player.hasInfiniteMaterials()) {
			int paper = 0;
			for (ItemStack stack : player.getInventory()) {
				if (stack.is(Items.PAPER)) paper += stack.getCount();
			}
			film = "Paper " + paper + "  ";
		}
		String info = PolaroidClient.printing() ? "Printing..."
				: film + Settings.size.width + "x" + Settings.size.height;
		int middle = (left + right) / 2;
		graphics.text(minecraft.font, info, middle - minecraft.font.width(info) / 2, bottom + 3, INK, false);

		// the settings, where their buttons appear
		if (minecraft.gui.screen() == null) {
			String[] lines = { Settings.sizeLabel(Settings.size), Settings.zoomLabel(Settings.zoom),
					Settings.timeLabel(Settings.time), "Hold Alt to edit" };
			int edge = graphics.guiWidth() - 6;
			int y = graphics.guiHeight() - 6 - lines.length * 11;
			for (int i = 0; i < lines.length; i++) {
				int color = i == lines.length - 1 ? 0xFFB0B0B0 : 0xFFFFFFFF;
				graphics.text(minecraft.font, lines[i], edge - minecraft.font.width(lines[i]), y + i * 11, color, true);
			}
		}
	}

	private static String clock(Minecraft minecraft) {
		return switch (Settings.time) {
			case OFF -> null;
			case REAL -> LocalTime.now().format(CLOCK);
			case GAME -> {
				// a day is 24000 ticks and starts at 06:00
				long ticks = Math.floorMod(minecraft.level.getOverworldClockTime() + 6000, 24000L);
				yield String.format("%02d:%02d", ticks / 1000, ticks % 1000 * 60 / 1000);
			}
		};
	}
}
