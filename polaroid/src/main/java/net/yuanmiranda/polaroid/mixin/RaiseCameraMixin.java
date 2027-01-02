package net.yuanmiranda.polaroid.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.yuanmiranda.polaroid.Aim;
import net.yuanmiranda.polaroid.PolaroidClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Moves the camera in the hand up to the middle of the view. */
@Mixin(FirstPersonHandsAndItemsRenderer.class)
abstract class RaiseCameraMixin {
	@Unique
	private PoseStack polaroid$pushed;

	@Inject(method = "submitArmWithItem", at = @At("HEAD"), cancellable = true)
	private void polaroid$raise(PlayerRenderState player, FirstPersonHandsAndItemsRenderState hands, float a, float b,
			InteractionHand hand, float c, ItemStack stack, float d, PoseStack pose, SubmitNodeCollector collector,
			int light, CallbackInfo ci) {
		polaroid$pushed = null;
		float progress = Aim.progress();
		if (progress <= 0 || !PolaroidClient.isCamera(stack)) return;
		if (progress > 0.98f) {
			ci.cancel(); // looking through it now
			return;
		}
		boolean right = (hand == InteractionHand.MAIN_HAND)
				== (Minecraft.getInstance().player.getMainArm() == HumanoidArm.RIGHT);
		pose.pushPose();
		// puts the eyepiece of the model on the crosshair, close to the eye
		pose.translate((right ? -0.466f : 0.654f) * progress, 0.254f * progress, 0.4f * progress);
		polaroid$pushed = pose;
	}

	@Inject(method = "submitArmWithItem", at = @At("RETURN"))
	private void polaroid$lower(CallbackInfo ci) {
		if (polaroid$pushed != null) polaroid$pushed.popPose();
		polaroid$pushed = null;
	}
}
