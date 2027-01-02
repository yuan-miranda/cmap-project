package net.yuanmiranda.polaroid;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Polaroid implements ModInitializer {
	static final int SIZE = 128;
	static final int MAX_BYTES = 30_000;
	private static final long COOLDOWN_MILLIS = 3_000;
	private static final Logger LOGGER = LoggerFactory.getLogger("polaroid");
	private static final Map<UUID, Long> LAST = new ConcurrentHashMap<>();

	/** A JPEG of one to four maps, sent by the client after it took the picture. */
	public record Photo(byte[] jpeg) implements CustomPacketPayload {
		public static final Type<Photo> TYPE = new Type<>(Identifier.fromNamespaceAndPath("polaroid", "photo"));
		static final StreamCodec<RegistryFriendlyByteBuf, Photo> CODEC =
				ByteBufCodecs.byteArray(MAX_BYTES).map(Photo::new, Photo::jpeg).cast();

		@Override
		public Type<Photo> type() {
			return TYPE;
		}
	}

	static boolean isCamera(ItemStack stack) {
		CustomData data = stack.get(DataComponents.CUSTOM_DATA);
		return stack.is(Items.SPYGLASS) && data != null && data.copyTag().getBooleanOr("polaroid", false);
	}

	@Override
	public void onInitialize() {
		PayloadTypeRegistry.serverboundPlay().register(Photo.TYPE, Photo.CODEC);
		ServerPlayNetworking.registerGlobalReceiver(Photo.TYPE,
				(photo, context) -> print(context.player(), photo.jpeg()));
	}

	/** Runs on the server thread. */
	private static void print(ServerPlayer player, byte[] jpeg) {
		if (!isCamera(player.getMainHandItem()) && !isCamera(player.getOffhandItem())) return;
		if (!FabricLoader.getInstance().isModLoaded("image2map")) {
			say(player, "This server needs image2map for photos");
			return;
		}
		long now = System.currentTimeMillis();
		if (now - LAST.getOrDefault(player.getUUID(), 0L) < COOLDOWN_MILLIS) {
			say(player, "The camera is still printing");
			return;
		}
		BufferedImage image = read(jpeg);
		if (image == null) return;
		// one sheet of paper for every map
		int sheets = image.getWidth() / SIZE * (image.getHeight() / SIZE);
		boolean free = player.hasInfiniteMaterials();
		if (!free && count(player) < sheets) {
			say(player, sheets == 1 ? "You need paper to print a photo" : "This size needs " + sheets + " paper");
			return;
		}

		LAST.put(player.getUUID(), now);
		if (!free) {
			int left = sheets;
			for (int i = 0; left > 0 && i < player.getInventory().getContainerSize(); i++) {
				ItemStack stack = player.getInventory().getItem(i);
				if (stack.is(Items.PAPER)) {
					int used = Math.min(left, stack.getCount());
					stack.shrink(used);
					left -= used;
				}
			}
		}
		var server = player.level().getServer();
		CompletableFuture.supplyAsync(() -> Printer.render(image)).whenCompleteAsync((canvas, error) -> {
			if (error != null) {
				LOGGER.error("Could not print a photo", error);
				say(player, "The photo did not print");
				if (!free) give(player, new ItemStack(Items.PAPER, sheets));
				return;
			}
			String name = player.getName().getString();
			String date = LocalDate.now(ZoneId.of("Asia/Singapore"))
					.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH));
			give(player, Printer.toItem(canvas, player, "Photo by " + name + ", " + date, image.getWidth(), image.getHeight()));
		}, server);
	}

	private static int count(ServerPlayer player) {
		int paper = 0;
		for (ItemStack stack : player.getInventory()) {
			if (stack.is(Items.PAPER)) paper += stack.getCount();
		}
		return paper;
	}

	private static void give(ServerPlayer player, ItemStack stack) {
		if (!player.getInventory().add(stack)) player.spawnAtLocation(player.level(), stack);
	}

	private static void say(ServerPlayer player, String text) {
		player.sendOverlayMessage(Component.literal(text));
	}

	/** Checks the size before decoding, so a made-up packet cannot make the server unpack a huge image. */
	private static BufferedImage read(byte[] jpeg) {
		try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(jpeg))) {
			var readers = ImageIO.getImageReaders(in);
			if (!readers.hasNext()) return null;
			ImageReader reader = readers.next();
			try {
				reader.setInput(in);
				int width = reader.getWidth(0);
				int height = reader.getHeight(0);
				if (width != SIZE && width != SIZE * 2 || height != SIZE && height != SIZE * 2) return null;
				return reader.read(0);
			} finally {
				reader.dispose();
			}
		} catch (Exception e) {
			return null;
		}
	}
}
