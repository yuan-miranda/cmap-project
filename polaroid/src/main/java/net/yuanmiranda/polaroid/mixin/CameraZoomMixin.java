package net.yuanmiranda.polaroid.mixin;

import net.minecraft.client.Camera;
import net.yuanmiranda.polaroid.Aim;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The zoom chosen in the camera settings, only while looking through the camera. */
@Mixin(Camera.class)
abstract class CameraZoomMixin {
	@Inject(method = "calculateFov", at = @At("RETURN"), cancellable = true)
	private void polaroid$zoom(float partialTick, CallbackInfoReturnable<Float> cir) {
		float progress = Aim.progress();
		if (progress > 0) cir.setReturnValue(cir.getReturnValueF() / (1 + (Aim.zoom() - 1) * progress));
	}
}
