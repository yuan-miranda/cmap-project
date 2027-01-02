package net.yuanmiranda.polaroid;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.CompletableFuture;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.event.client.player.ClientPreAttackCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;

public final class PolaroidClient implements ClientModInitializer {
	/** Ticks to wait so a frame without the HUD and hand has been drawn. */
	private static final int WAIT = 3;
	/** The server's cooldown between photos, in ticks. */
	private static final int COOLDOWN = 60;
	private static int cooldown;
	private boolean open;
	private boolean released = true;
	private boolean taking;
	private int countdown;
	private boolean hidHud;

	public static boolean isCamera(ItemStack stack) {
		return Polaroid.isCamera(stack);
	}

	static boolean printing() {
		return cooldown > 0;
	}

	@Override
	public void onInitializeClient() {
		// first, so the hotbar and chat are drawn on top of it
		HudElementRegistry.addFirst(Identifier.fromNamespaceAndPath("polaroid", "viewfinder"), Viewfinder::draw);
		Settings.load();
		// left click opens and closes the viewfinder
		ClientPreAttackCallback.EVENT.register((minecraft, player, clickCount) -> {
			if (!Polaroid.isCamera(player.getMainHandItem())
					|| !ClientPlayNetworking.canSend(Polaroid.Photo.TYPE)) return false;
			if (clickCount != 0) open = !open;
			return true; // no punching or mining with the camera
		});
		// right click takes a photo at once
		UseItemCallback.EVENT.register((player, level, hand) -> {
			if (!level.isClientSide() || !Polaroid.isCamera(player.getItemInHand(hand))
					|| !ClientPlayNetworking.canSend(Polaroid.Photo.TYPE)) return InteractionResult.PASS;
			if (released && !taking && cooldown == 0) snap(Minecraft.getInstance());
			released = false; // holding the button takes only one
			return InteractionResult.FAIL; // no spyglass zoom
		});
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
	}

	private void snap(Minecraft minecraft) {
		taking = true;
		hidHud = !minecraft.gui.hud.isHidden();
		if (hidHud) minecraft.gui.hud.toggle();
		countdown = WAIT;
	}

	private void tick(Minecraft minecraft) {
		if (cooldown > 0) cooldown--;
		if (!minecraft.options.keyUse.isDown()) released = true;
		if (open && (minecraft.player == null || !Aim.holdingCamera(minecraft.player))) open = false;
		Aim.tick(open);
		// holding Alt frees the mouse for the settings in the corner
		if (open && minecraft.gui.screen() == null && InputConstants.isKeyDown(InputConstants.KEY_LALT)) {
			minecraft.gui.setScreen(new SettingsScreen());
		}
		if (countdown > 0 && --countdown == 0) {
			Screenshot.takeScreenshot(minecraft.gameRenderer.mainRenderTarget(), shot -> send(minecraft, shot));
		}
	}

	private void send(Minecraft minecraft, NativeImage shot) {
		Settings.Size size = Settings.size;
		int guiWidth = minecraft.getWindow().getGuiScaledWidth();
		int guiHeight = minecraft.getWindow().getGuiScaledHeight();
		Frame frame = Frame.of(guiWidth, guiHeight, size);
		BufferedImage photo;
		try (shot) {
			photo = shrink(shot, frame, guiWidth, guiHeight, size);
		}
		minecraft.execute(() -> {
			if (hidHud && minecraft.gui.hud.isHidden()) minecraft.gui.hud.toggle();
			if (minecraft.player != null) minecraft.player.playSound(SoundEvents.SPYGLASS_USE, 1, 1.6f);
			taking = false;
			cooldown = COOLDOWN;
		});
		CompletableFuture.runAsync(() -> {
			float quality = 0.92f;
			byte[] jpeg = encode(photo, quality);
			// big photos are squeezed until they fit in one packet
			while (jpeg.length > Polaroid.MAX_BYTES && quality > 0.2f) jpeg = encode(photo, quality -= 0.1f);
			byte[] data = jpeg;
			minecraft.execute(() -> {
				if (ClientPlayNetworking.canSend(Polaroid.Photo.TYPE)) {
					ClientPlayNetworking.send(new Polaroid.Photo(data));
				}
			});
		});
	}

	/** What is inside the frame, averaged down to the photo's size. */
	private static BufferedImage shrink(NativeImage shot, Frame frame, int guiWidth, int guiHeight, Settings.Size size) {
		double scaleX = (double) shot.getWidth() / guiWidth;
		double scaleY = (double) shot.getHeight() / guiHeight;
		double left = frame.left() * scaleX;
		double top = frame.top() * scaleY;
		double stepX = frame.width() * scaleX / size.width;
		double stepY = frame.height() * scaleY / size.height;
		BufferedImage out = new BufferedImage(size.width, size.height, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < size.height; y++) {
			int fromY = (int) (top + y * stepY);
			int toY = Math.min(shot.getHeight(), Math.max(fromY + 1, (int) (top + (y + 1) * stepY)));
			for (int x = 0; x < size.width; x++) {
				int fromX = (int) (left + x * stepX);
				int toX = Math.min(shot.getWidth(), Math.max(fromX + 1, (int) (left + (x + 1) * stepX)));
				int r = 0, g = 0, b = 0, count = 0;
				for (int sy = fromY; sy < toY; sy++) {
					for (int sx = fromX; sx < toX; sx++) {
						int argb = shot.getPixel(sx, sy);
						r += argb >> 16 & 255;
						g += argb >> 8 & 255;
						b += argb & 255;
						count++;
					}
				}
				if (count > 0) out.setRGB(x, y, r / count << 16 | g / count << 8 | b / count);
			}
		}
		return out;
	}

	private static byte[] encode(BufferedImage image, float quality) {
		ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (var out = ImageIO.createImageOutputStream(bytes)) {
			writer.setOutput(out);
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(quality);
			writer.write(null, new IIOImage(image, null, null), param);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		} finally {
			writer.dispose();
		}
		return bytes.toByteArray();
	}
}
