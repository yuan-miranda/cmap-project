package net.yuanmiranda.clan.mixin;

import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.server.level.ServerPlayer;
import net.yuanmiranda.clan.Chat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** /focus and /mute: drops messages for one player, while everyone else and other mods still get them. */
@Mixin(ServerPlayer.class)
public class ServerPlayerMixin {
	@Inject(method = "sendChatMessage", at = @At("HEAD"), cancellable = true)
	private void focusChat(OutgoingChatMessage message, boolean filtered, ChatType.Bound type, CallbackInfo info) {
		if (Chat.hides((ServerPlayer) (Object) this, message, type)) info.cancel();
	}

	@Inject(method = "sendSystemMessage(Lnet/minecraft/network/chat/Component;Z)V", at = @At("HEAD"), cancellable = true)
	private void focusSystem(Component message, boolean overlay, CallbackInfo info) {
		if (!overlay && Chat.hidesSystem((ServerPlayer) (Object) this, message)) info.cancel();
	}
}
