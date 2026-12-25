package net.yuanmiranda.breeding.mixin;

import net.minecraft.world.entity.AgeableMob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** A negative age is the time a baby still has to grow. Vanilla starts at -24000 (20 minutes). */
@Mixin(AgeableMob.class)
public class BabyGrowthMixin {
	@ModifyVariable(method = "setAge", at = @At("HEAD"), argsOnly = true)
	private int fastBreeding$growth(int age) {
		return Math.max(age, -2 * 60 * 20);
	}
}
