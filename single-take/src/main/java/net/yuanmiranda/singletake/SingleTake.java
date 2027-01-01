package net.yuanmiranda.singletake;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;

/** Moves one block from a shulker box in the player's inventory into their hotbar. */
public final class SingleTake implements ModInitializer {
	/** "Give me one of this": sent by the client when Easy Place has none of the block. */
	public record Take(Item item) implements CustomPacketPayload {
		public static final Type<Take> TYPE = new Type<>(Identifier.fromNamespaceAndPath("single-take", "take"));
		static final StreamCodec<RegistryFriendlyByteBuf, Take> CODEC =
				ByteBufCodecs.registry(Registries.ITEM).map(Take::new, Take::item);

		@Override
		public Type<Take> type() {
			return TYPE;
		}
	}

	@Override
	public void onInitialize() {
		PayloadTypeRegistry.serverboundPlay().register(Take.TYPE, Take.CODEC);
		ServerPlayNetworking.registerGlobalReceiver(Take.TYPE, (payload, context) -> take(context.player(), payload.item()));
	}

	private static void take(ServerPlayer player, Item wanted) {
		if (!player.isAlive() || player.isSpectator() || player.hasInfiniteMaterials()) return;
		Inventory inventory = player.getInventory();
		// already carrying one (also a repeated request): nothing to take
		if (inventory.contains(stack -> stack.is(wanted))) return;
		int target = freeSlot(inventory);
		if (target < 0) return;

		for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
			ItemStack box = inventory.getItem(slot);
			if (box.getCount() != 1 || !(box.getItem() instanceof BlockItem block && block.getBlock() instanceof ShulkerBoxBlock)) continue;
			NonNullList<ItemStack> contents = NonNullList.withSize(27, ItemStack.EMPTY);
			box.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).copyInto(contents);
			for (ItemStack stack : contents) {
				// plain blocks only, so nothing renamed or holding data is taken out
				if (!stack.is(wanted) || !stack.getComponentsPatch().isEmpty()) continue;
				ItemStack one = stack.split(1);
				box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(contents));
				inventory.setItem(target, one);
				player.inventoryMenu.broadcastChanges();
				return;
			}
		}
	}

	/** The held slot if empty, else another empty hotbar slot, else any empty slot. */
	private static int freeSlot(Inventory inventory) {
		if (inventory.getItem(inventory.getSelectedSlot()).isEmpty()) return inventory.getSelectedSlot();
		return inventory.getFreeSlot();
	}
}
