package net.yuanmiranda.polaroid;

import java.awt.image.BufferedImage;

import eu.pb4.mapcanvas.api.core.CanvasImage;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import space.essem.image2map.Image2Map;
import space.essem.image2map.renderer.MapRenderer;

/** The only class that touches image2map, so the rest loads without it. */
final class Printer {
	private Printer() {}

	static CanvasImage render(BufferedImage image) {
		return MapRenderer.render(image, Image2Map.DitherMode.FLOYD, image.getWidth(), image.getHeight());
	}

	/** One map, or for bigger photos image2map's bundle that fills a wall of item frames at once. */
	static ItemStack toItem(CanvasImage canvas, ServerPlayer player, String caption, int width, int height) {
		var maps = MapRenderer.toVanillaItems(canvas, player.level(), "polaroid");
		ItemStack item = Image2Map.toSingleStack(maps, "polaroid", width, height).create();
		item.set(DataComponents.CUSTOM_NAME, Component.literal(caption));
		return item;
	}
}
