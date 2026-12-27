package net.yuanmiranda.trial.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.trialspawner.TrialSpawnerStateData;
import net.yuanmiranda.trial.VaultCooldown;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TrialSpawnerStateData.class)
public class TrialSpawnerStateDataMixin {
	@Shadow
	long cooldownEndsAt;

	/** Spawners already waiting get at most the current /spawnercooldown time more. */
	@Inject(method = "isCooldownFinished", at = @At("HEAD"))
	private void shortenRunning(ServerLevel level, CallbackInfoReturnable<Boolean> result) {
		cooldownEndsAt = Math.min(cooldownEndsAt, level.getGameTime() + VaultCooldown.spawnerTicks());
	}
}
