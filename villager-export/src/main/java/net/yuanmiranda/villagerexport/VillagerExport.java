package net.yuanmiranda.villagerexport;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.trading.MerchantOffer;

public class VillagerExport implements ClientModInitializer {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final String[] LEVELS = {"Novice", "Apprentice", "Journeyman", "Expert", "Master"};

	/** The last villager or wandering trader right clicked. */
	private static Entity trader;

	@Override
	public void onInitializeClient() {
		UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
			if (level.isClientSide()) trader = entity instanceof AbstractVillager ? entity : null;
			return InteractionResult.PASS;
		});

		ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
			if (!(screen instanceof MerchantScreen merchant)) return;
			// the trade window is 276 x 166 and centred; the button sits above its right edge
			int x = (width - 276) / 2 + 276 - 70;
			int y = (height - 166) / 2 - 22;
			Screens.getWidgets(screen).add(Button.builder(Component.literal("Copy JSON"), button -> {
				MerchantMenu menu = merchant.getMenu();
				if (menu.getOffers().isEmpty()) return;
				client.keyboardHandler.setClipboard(GSON.toJson(export(client, merchant)));
				button.setMessage(Component.literal("Copied!"));
			}).bounds(x, y, 70, 20).build());
		});
	}

	private static JsonObject export(Minecraft client, MerchantScreen screen) {
		MerchantMenu menu = screen.getMenu();
		JsonObject root = new JsonObject();
		root.addProperty("name", screen.getTitle().getString());
		int level = menu.getTraderLevel();
		if (menu.showProgressBar() && level >= 1 && level <= LEVELS.length) {
			root.addProperty("level", LEVELS[level - 1]);
		}
		if (trader != null) {
			if (trader.hasCustomName()) root.addProperty("nametag", trader.getCustomName().getString());
			if (trader instanceof Villager villager) {
				root.addProperty("profession", villager.getVillagerData().profession().getRegisteredName());
			}
			JsonObject position = new JsonObject();
			position.addProperty("x", trader.getBlockX());
			position.addProperty("y", trader.getBlockY());
			position.addProperty("z", trader.getBlockZ());
			root.add("position", position);
			root.addProperty("dimension", trader.level().dimension().identifier().toString());
			root.addProperty("uuid", trader.getStringUUID());
		}

		JsonArray trades = new JsonArray();
		for (MerchantOffer offer : menu.getOffers()) {
			JsonObject trade = new JsonObject();
			JsonArray cost = new JsonArray();
			cost.add(item(offer.getCostA()));
			if (!offer.getCostB().isEmpty()) cost.add(item(offer.getCostB()));
			trade.add("cost", cost);
			trade.add("result", item(offer.getResult()));
			trade.addProperty("baseCount", offer.getBaseCostA().getCount());
			trade.addProperty("uses", offer.getUses());
			trade.addProperty("maxUses", offer.getMaxUses());
			trade.addProperty("outOfStock", offer.isOutOfStock());
			trades.add(trade);
		}
		root.add("trades", trades);
		return root;
	}

	private static JsonObject item(ItemStack stack) {
		JsonObject json = new JsonObject();
		json.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		json.addProperty("name", stack.getHoverName().getString());
		json.addProperty("count", stack.getCount());
		JsonObject enchantments = new JsonObject();
		for (var type : new net.minecraft.core.component.DataComponentType[] {DataComponents.ENCHANTMENTS, DataComponents.STORED_ENCHANTMENTS}) {
			Object value = stack.get(type);
			if (value instanceof ItemEnchantments found) {
				found.entrySet().forEach(e -> enchantments.addProperty(e.getKey().getRegisteredName(), e.getIntValue()));
			}
		}
		if (enchantments.size() > 0) json.add("enchantments", enchantments);
		var potion = stack.get(DataComponents.POTION_CONTENTS);
		if (potion != null) potion.potion().ifPresent(p -> json.addProperty("potion", p.getRegisteredName()));
		return json;
	}
}
