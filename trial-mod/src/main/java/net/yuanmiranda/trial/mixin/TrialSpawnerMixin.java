package net.yuanmiranda.trial.mixin;

import net.minecraft.world.level.block.entity.trialspawner.TrialSpawner;
import net.yuanmiranda.trial.VaultCooldown;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TrialSpawner.class)
public class TrialSpawnerMixin {
	/** The /spawnercooldown time, unless a spawner was set up with something shorter than both it and vanilla's 30 minutes. */
	@Inject(method = "getTargetCooldownLength", at = @At("RETURN"), cancellable = true)
	private void shorten(CallbackInfoReturnable<Integer> result) {
		int own = result.getReturnValueI();
		int set = VaultCooldown.spawnerTicks();
		result.setReturnValue(own < 30 * 60 * 20 ? Math.min(own, set) : set);
	}
}
