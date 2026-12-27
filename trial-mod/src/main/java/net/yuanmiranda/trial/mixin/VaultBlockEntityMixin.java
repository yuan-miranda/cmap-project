package net.yuanmiranda.trial.mixin;

import com.mojang.serialization.Codec;
import net.minecraft.core.UUIDUtil;
import net.minecraft.world.level.block.entity.vault.VaultBlockEntity;
import net.minecraft.world.level.block.entity.vault.VaultServerData;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.yuanmiranda.trial.RewardTimes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.UUID;

/** Saves the reward times with the vault, so a restart does not restart the cooldown. */
@Mixin(VaultBlockEntity.class)
public class VaultBlockEntityMixin {
	@Unique
	private static final Codec<Map<UUID, Long>> TIMES = Codec.unboundedMap(UUIDUtil.STRING_CODEC, Codec.LONG);

	@Shadow @Final
	private VaultServerData serverData;

	@Inject(method = "saveAdditional", at = @At("TAIL"))
	private void save(ValueOutput output, CallbackInfo info) {
		output.store("reward_times", TIMES, ((RewardTimes) serverData).rewardTimes());
	}

	@Inject(method = "loadAdditional", at = @At("TAIL"))
	private void load(ValueInput input, CallbackInfo info) {
		Map<UUID, Long> times = ((RewardTimes) serverData).rewardTimes();
		times.clear();
		input.read("reward_times", TIMES).ifPresent(times::putAll);
	}
}
