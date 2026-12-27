package net.yuanmiranda.clan.mixin;

import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.server.level.ServerPlayer;
import net.yuanmiranda.clan.ClanMod;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** /focus: drops public chat for one player, while everyone else and other mods still get it. */
@Mixin(ServerPlayer.class)
public class ServerPlayerMixin {
	@Inject(method = "sendChatMessage", at = @At("HEAD"), cancellable = true)
	private void focus(OutgoingChatMessage message, boolean filtered, ChatType.Bound type, CallbackInfo info) {
		ServerPlayer self = (ServerPlayer) (Object) this;
		// private messages and team messages have other chat types
		if (!type.chatType().is(ChatType.CHAT)) return;
		if (type.name().getString().contains(self.getScoreboardName())) return; // their own
		if (ClanMod.hidesChat(self, message.content().getString())) info.cancel();
	}
}
