package net.yuanmiranda.singletake.mixin;

import net.minecraft.world.item.ItemStack;
import net.yuanmiranda.singletake.Request;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Only Easy Place: Litematica's pick block key is left alone. */
@Pseudo
@Mixin(targets = "fi.dy.masa.litematica.util.WorldUtils", remap = false)
public abstract class OldEasyPlaceMixin {
	@ModifyArg(method = "doEasyPlaceAction", index = 0, at = @At(value = "INVOKE",
			target = "Lfi/dy/masa/litematica/util/InventoryUtils;schematicWorldPickBlock(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/Level;Lnet/minecraft/client/Minecraft;)V"))
	private static ItemStack singleTake(ItemStack stack) {
		return Request.beforePick(stack);
	}
}
