package net.yuanmiranda.trial.mixin;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.vault.VaultServerData;
import net.yuanmiranda.trial.RewardTimes;
import net.yuanmiranda.trial.VaultCooldown;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Mixin(VaultServerData.class)
public class VaultServerDataMixin implements RewardTimes {
	@Shadow @Final
	private Set<UUID> rewardedPlayers;

	@Unique
	private final Map<UUID, Long> rewardTimes = new HashMap<>();

	@Override
	public Map<UUID, Long> rewardTimes() {
		return rewardTimes;
	}

	@Inject(method = "addToRewardedPlayers", at = @At("HEAD"))
	private void remember(Player player, CallbackInfo info) {
		rewardTimes.put(player.getUUID(), System.currentTimeMillis());
	}

	// the vault asks both of these: one to light up for a player, one when they use a key
	@Inject(method = "hasRewardedPlayer", at = @At("HEAD"))
	private void refreshOnUse(Player player, CallbackInfoReturnable<Boolean> result) {
		refresh();
	}

	@Inject(method = "getRewardedPlayers", at = @At("HEAD"))
	private void refreshOnLook(CallbackInfoReturnable<Set<UUID>> result) {
		refresh();
	}

	/** Forgets players who were rewarded longer ago than the cooldown. One from before this mod starts counting now. */
	@Unique
	private void refresh() {
		long now = System.currentTimeMillis();
		rewardedPlayers.removeIf(id -> now - rewardTimes.computeIfAbsent(id, k -> now) >= VaultCooldown.millis());
		rewardTimes.keySet().retainAll(rewardedPlayers);
	}
}
