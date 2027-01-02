package net.yuanmiranda.polaroid;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class SettingsScreen extends Screen {
	SettingsScreen() {
		super(Component.literal("Camera settings"));
	}

	static final int BUTTON_WIDTH = 72;
	static final int HEIGHT = 68;

	@Override
	protected void init() {
		// bottom right corner, so the viewfinder stays in view
		int x = width - BUTTON_WIDTH - 6;
		int y = height - HEIGHT - 6;
		addRenderableWidget(CycleButton.<Settings.Size>builder(
						size -> Component.literal(Settings.sizeLabel(size)), Settings.size)
				.withValues(Settings.Size.values())
				.displayOnlyValue()
				.create(x, y, BUTTON_WIDTH, 20, Component.literal("Size"), (button, value) -> Settings.size = value));
		addRenderableWidget(CycleButton.<Float>builder(
						zoom -> Component.literal(Settings.zoomLabel(zoom)), Settings.zoom)
				.withValues(Settings.ZOOMS)
				.displayOnlyValue()
				.create(x, y + 24, BUTTON_WIDTH, 20, Component.literal("Zoom"), (button, value) -> Settings.zoom = value));
		addRenderableWidget(CycleButton.<Settings.Time>builder(
						time -> Component.literal(Settings.timeLabel(time)), Settings.time)
				.withValues(Settings.Time.values())
				.displayOnlyValue()
				.create(x, y + 48, BUTTON_WIDTH, 20, Component.literal("Clock"), (button, value) -> Settings.time = value));
	}

	/** The cursor is only out while Alt is held. */
	@Override
	public void tick() {
		if (!InputConstants.isKeyDown(InputConstants.KEY_LALT)) onClose();
	}

	/** No blur or darkening: only the buttons are added to what you see. */
	@Override
	public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
	}

	@Override
	public void onClose() {
		Settings.save();
		super.onClose();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
