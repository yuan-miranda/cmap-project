package net.yuanmiranda.polaroid;

/** The part of the view that ends up in the photo, in GUI pixels. */
record Frame(int left, int top, int width, int height) {
	static Frame of(int guiWidth, int guiHeight, Settings.Size size) {
		// leaves room around the border
		int height = Math.round(guiHeight * 0.6f);
		int width = height * size.width / size.height;
		// and for the settings buttons at the right edge
		int widest = Math.min(Math.round(guiWidth * 0.86f), guiWidth - 170);
		if (width > widest) {
			width = widest;
			height = width * size.height / size.width;
		}
		// centred, but lifted if needed so the border stays above the hearts
		int top = Math.max(6, Math.min((guiHeight - height) / 2, guiHeight - 52 - Viewfinder.CHIN - height));
		return new Frame((guiWidth - width) / 2, top, width, height);
	}
}
