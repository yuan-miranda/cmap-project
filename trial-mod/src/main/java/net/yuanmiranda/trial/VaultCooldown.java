package net.yuanmiranda.trial;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;

import java.util.List;

/** The cooldowns of vaults (/vaultcooldown) and trial spawners (/spawnercooldown). */
public class VaultCooldown implements ModInitializer {
	private static final Cooldown VAULT = new Cooldown("vaultcooldown", "vault-cooldown.txt", "Vault cooldown", "1h", 0,
			List.of("off", "1m", "5m", "15m", "30m", "1h", "3h", "6h", "12h", "1d"));
	private static final Cooldown SPAWNER = new Cooldown("spawnercooldown", "spawner-cooldown.txt", "Trial spawner cooldown", "4m", 10_000,
			List.of("30s", "1m", "2m", "4m", "10m", "15m", "30m", "1h", "3h", "1d"));

	public static long millis() {
		return VAULT.millis();
	}

	public static int spawnerTicks() {
		return (int) (SPAWNER.millis() / 50);
	}

	@Override
	public void onInitialize() {
		VAULT.load();
		SPAWNER.load();
		CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
			VAULT.register(dispatcher);
			SPAWNER.register(dispatcher);
		});
	}
}
