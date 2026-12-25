package net.yuanmiranda.trial.mixin;

import net.minecraft.world.level.block.entity.trialspawner.TrialSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TrialSpawner.class)
public class TrialSpawnerMixin {
	/** 4 minutes, unless a spawner was set up with something shorter. */
	@Inject(method = "getTargetCooldownLength", at = @At("RETURN"), cancellable = true)
	private void shorten(CallbackInfoReturnable<Integer> result) {
		result.setReturnValue(Math.min(result.getReturnValueI(), 4 * 60 * 20));
	}
}
