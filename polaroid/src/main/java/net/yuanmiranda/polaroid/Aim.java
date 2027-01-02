package net.yuanmiranda.polaroid;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.Player;
import net.minecraft.util.Mth;

/** How far the camera is raised to the eye, from 0 (in the hand) to 1 (looking through it). */
public final class Aim {
	static final int RAISE_TICKS = 5;
	private static int ticks;
	private static int previous;

	private Aim() {}

	static void tick(boolean raising) {
		previous = ticks;
		ticks = raising ? Math.min(RAISE_TICKS, ticks + 1) : Math.max(0, ticks - 1);
	}

	/** Smoothed for the current frame. */
	public static float progress() {
		float partial = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(true);
		float linear = Mth.lerp(partial, previous, ticks) / RAISE_TICKS;
		return 1 - (1 - linear) * (1 - linear); // quick start, soft stop
	}

	public static float zoom() {
		return Settings.zoom;
	}

	static boolean holdingCamera(Player player) {
		return Polaroid.isCamera(player.getMainHandItem()) || Polaroid.isCamera(player.getOffhandItem());
	}

	/** Which side of the screen the camera is held on. */
	static boolean isRightHanded(Player player) {
		return Polaroid.isCamera(player.getMainHandItem()) == (player.getMainArm() == HumanoidArm.RIGHT);
	}
}
