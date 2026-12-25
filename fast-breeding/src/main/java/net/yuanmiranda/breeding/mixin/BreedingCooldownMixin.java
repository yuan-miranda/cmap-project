package net.yuanmiranda.breeding.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/** The game gives parents a 6000 tick (5 minute) cooldown in these places. */
@Mixin(targets = {
	"net.minecraft.world.entity.animal.Animal",
	"net.minecraft.world.entity.animal.fox.Fox$FoxBreedGoal",
	"net.minecraft.world.entity.animal.turtle.Turtle$TurtleBreedGoal",
	"net.minecraft.world.entity.ai.behavior.VillagerMakeLove"
})
public class BreedingCooldownMixin {
	@ModifyConstant(method = {"finalizeSpawnChildFromBreeding", "breed"}, constant = @Constant(intValue = 6000), require = 1)
	private int fastBreeding$cooldown(int vanilla) {
		return 30 * 20;
	}
}
