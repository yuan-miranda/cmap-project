package net.yuanmiranda.clan;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundClearTitlesPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * /lockscreen <name> <reason> (operators): until /unlockscreen, the player is blind, sees the reason on screen,
 * cannot move, build, fight, chat or be hurt, and can only send /ticket appeal. Saved in the world's locks.json.
 */
public final class Lock {
	private static final Logger LOGGER = LoggerFactory.getLogger("clans");
	private static final Gson GSON = new Gson();
	private static final Identifier FROZEN = Identifier.fromNamespaceAndPath("clans", "locked");

	private static Map<String, String> locks = new TreeMap<>(); // lower case name -> reason
	private static Path file;

	private Lock() {}

	public static boolean isLocked(Player player) {
		return locks.containsKey(key(player.getScoreboardName()));
	}

	/** The commands a locked player may still use. Logging in has to stay possible. */
	public static boolean allows(String command) {
		String[] words = command.trim().split("\\s+");
		return words[0].equals("login") || words[0].equals("l") || words[0].equals("register") || words[0].equals("reg")
				|| words.length > 1 && words[0].equals("ticket") && words[1].equals("appeal");
	}

	/** Tells a locked player why nothing happens. */
	public static void remind(ServerPlayer player) {
		player.sendSystemMessage(Component.literal("You are locked: " + locks.get(key(player.getScoreboardName()))).withStyle(ChatFormatting.RED, ChatFormatting.BOLD));
		player.sendSystemMessage(Component.literal("The only way to answer is /ticket appeal <your message>").withStyle(ChatFormatting.YELLOW)
				.append(Component.literal(" [Appeal]").withStyle(style -> style.withColor(ChatFormatting.GREEN)
						.withClickEvent(new ClickEvent.SuggestCommand("/ticket appeal ")))));
	}

	private static String key(String name) {
		return name.toLowerCase(Locale.ROOT);
	}

	static void register() {
		ServerLifecycleEvents.SERVER_STARTING.register(Lock::load);

		AttackBlockCallback.EVENT.register((player, level, hand, pos, side) -> block(player));
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> block(player));
		UseItemCallback.EVENT.register((player, level, hand) -> block(player));
		AttackEntityCallback.EVENT.register((player, level, hand, entity, hit) -> block(player));
		UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> block(player));
		PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, entity) -> !isLocked(player));
		ServerLivingEntityEvents.ALLOW_DAMAGE.register((victim, source, amount) -> !(victim instanceof ServerPlayer player && isLocked(player)));

		// every second, so it comes back after a death, a relog or a bucket of milk
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			if (server.getTickCount() % 20 != 0 || locks.isEmpty()) return;
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				if (isLocked(player)) hold(player, server.getTickCount() % 200 == 0);
			}
		});

		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
			dispatcher.register(Commands.literal("lockscreen")
					.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
					.then(Commands.argument("name", StringArgumentType.word())
							.suggests((c, b) -> SharedSuggestionProvider.suggest(c.getSource().getOnlinePlayerNames(), b))
							.then(Commands.argument("reason", StringArgumentType.greedyString()).executes(c -> {
								MinecraftServer server = c.getSource().getServer();
								String name = Chat.resolve(server, StringArgumentType.getString(c, "name"));
								if (name.equalsIgnoreCase(c.getSource().getTextName())) {
									c.getSource().sendFailure(Component.literal("You cannot lock yourself."));
									return 0;
								}
								locks.put(key(name), StringArgumentType.getString(c, "reason"));
								save();
								ServerPlayer target = online(server, name);
								if (target != null) {
									hold(target, true);
								}
								c.getSource().sendSuccess(() -> Component.literal("Locked " + name + (target == null ? ", applies when they join." : ".")
										+ " /unlockscreen " + name + " undoes it.").withStyle(ChatFormatting.GOLD), true);
								return 1;
							}))));
			dispatcher.register(Commands.literal("unlockscreen")
					.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
					.then(Commands.argument("name", StringArgumentType.word())
							.suggests((c, b) -> SharedSuggestionProvider.suggest(locks.keySet(), b))
							.executes(c -> {
								MinecraftServer server = c.getSource().getServer();
								String name = Chat.resolve(server, StringArgumentType.getString(c, "name"));
								if (locks.remove(key(name)) == null) {
									c.getSource().sendFailure(Component.literal(name + " is not locked."));
									return 0;
								}
								save();
								ServerPlayer target = online(server, name);
								if (target != null) release(target);
								c.getSource().sendSuccess(() -> Component.literal("Unlocked " + name + ".").withStyle(ChatFormatting.GOLD), true);
								return 1;
							})));
		});
		// someone unlocked while offline still has the saved blindness
		net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			ServerPlayer player = handler.getPlayer();
			if (isLocked(player)) hold(player, true);
			else {
				MobEffectInstance blind = player.getEffect(MobEffects.BLINDNESS);
				if (blind != null && blind.isInfiniteDuration()) release(player);
			}
		});
	}

	private static InteractionResult block(Player player) {
		return isLocked(player) ? InteractionResult.FAIL : InteractionResult.PASS;
	}

	private static ServerPlayer online(MinecraftServer server, String name) {
		return server.getPlayerList().getPlayers().stream().filter(p -> p.getScoreboardName().equalsIgnoreCase(name)).findFirst().orElse(null);
	}

	private static void hold(ServerPlayer player, boolean explain) {
		player.stopRiding();
		player.addEffect(new MobEffectInstance(MobEffects.BLINDNESS, MobEffectInstance.INFINITE_DURATION, 0, false, false));
		for (AttributeInstance attribute : List.of(player.getAttribute(Attributes.MOVEMENT_SPEED), player.getAttribute(Attributes.JUMP_STRENGTH))) {
			attribute.addOrUpdateTransientModifier(new AttributeModifier(FROZEN, -1, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
		}
		player.connection.send(new ClientboundSetTitlesAnimationPacket(0, 60, 0));
		player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(locks.get(key(player.getScoreboardName()))).withStyle(ChatFormatting.RED, ChatFormatting.BOLD)));
		player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("YOU ARE LOCKED").withStyle(ChatFormatting.DARK_RED, ChatFormatting.BOLD)));
		if (explain) {
			player.sendSystemMessage(Component.literal("Staff locked your account for breaking the server rules. You cannot move, build or chat until they unlock you.").withStyle(ChatFormatting.GOLD));
			remind(player);
		}
	}

	private static void release(ServerPlayer player) {
		player.removeEffect(MobEffects.BLINDNESS);
		player.getAttribute(Attributes.MOVEMENT_SPEED).removeModifier(FROZEN);
		player.getAttribute(Attributes.JUMP_STRENGTH).removeModifier(FROZEN);
		player.connection.send(new ClientboundClearTitlesPacket(true));
		player.sendSystemMessage(Component.literal("You are no longer locked.").withStyle(ChatFormatting.GREEN));
	}

	private static void load(MinecraftServer server) {
		file = server.getWorldPath(LevelResource.ROOT).resolve("locks.json");
		locks = new TreeMap<>();
		try {
			if (Files.exists(file)) locks.putAll(GSON.fromJson(Files.readString(file), new TypeToken<Map<String, String>>() {}));
		} catch (IOException | RuntimeException e) {
			LOGGER.error("Could not read {}, locks will not be saved until it is fixed", file, e);
			file = null;
		}
	}

	private static void save() {
		if (file == null) return;
		try {
			Files.writeString(file, GSON.toJson(locks));
		} catch (IOException e) {
			LOGGER.error("Could not save {}", file, e);
		}
	}
}
