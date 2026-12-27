package net.yuanmiranda.clan.mixin;

import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket;
import net.minecraft.network.chat.LastSeenMessages;
import net.yuanmiranda.clan.Chat;
import net.yuanmiranda.clan.ClanMod;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Takes clan chat out before anything else sees it. Discord bridges read chat at this same point,
 * so the low priority number matters: it makes this run before theirs.
 */
@Mixin(value = ServerGamePacketListenerImpl.class, priority = 500)
public class ClanChatMixin {
	@Shadow
	public ServerPlayer player;

	@Inject(method = "broadcastChatMessage", at = @At("HEAD"), cancellable = true)
	private void clanChat(PlayerChatMessage message, CallbackInfo info) {
		if (Chat.silenced(player) || ClanMod.takeClanChat(player, message.signedContent())) info.cancel();
	}

	// timed out players: stopped here, before a bridge copies the command
	@Inject(method = "performUnsignedChatCommand", at = @At("HEAD"), cancellable = true)
	private void timeoutCommand(String command, CallbackInfo info) {
		if (Chat.silencedCommand(player, command)) info.cancel();
	}

	@Inject(method = "performSignedChatCommand", at = @At("HEAD"), cancellable = true)
	private void timeoutSignedCommand(ServerboundChatCommandSignedPacket packet, LastSeenMessages lastSeen, CallbackInfo info) {
		if (Chat.silencedCommand(player, packet.command())) info.cancel();
	}
}
