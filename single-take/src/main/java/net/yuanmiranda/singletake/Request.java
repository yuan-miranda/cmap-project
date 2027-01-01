package net.yuanmiranda.singletake;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.ItemStack;

/** Client side of Easy Place. */
public final class Request {
	private Request() {}

	/** Returns the stack Easy Place should pick: nothing when one is being fetched from a shulker box. */
	public static ItemStack beforePick(ItemStack needed) {
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null || needed.isEmpty() || player.hasInfiniteMaterials()
				|| !ClientPlayNetworking.canSend(SingleTake.Take.TYPE)
				|| player.getInventory().contains(stack -> stack.is(needed.getItem()))) return needed;
		ClientPlayNetworking.send(new SingleTake.Take(needed.getItem()));
		// stops Litematica from moving a whole shulker box into the hand meanwhile
		return ItemStack.EMPTY;
	}
}
