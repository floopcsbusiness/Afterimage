package dev.framewarp;

/** Render Scale: the world renders at a fraction of the window and FSR 1 upscales it before the GUI. */
public final class RenderScale {
	static final int[] PERCENTS = {100, 85, 77, 67, 59, 50};

	private RenderScale() {}

	static boolean on() {
		return Config.renderScale < 100;
	}

	/** A window dimension at the current scale, never 0. */
	static int scaled(int full) {
		return Math.max(1, Math.round(full * Config.renderScale / 100f));
	}

	/** Dev-only asserts for the scale math (no unit-test framework in this mod). */
	static void selfCheck() {
		int saved = Config.renderScale;
		try {
			Config.renderScale = 100;
			check(scaled(2560) == 2560, "100% keeps the size");
			Config.renderScale = 59;
			check(scaled(1366) == 806, "1366 at 59% -> 806");
			check(scaled(768) == 453, "768 at 59% -> 453");
			Config.renderScale = 50;
			check(scaled(1) == 1, "never 0");
			check(Config.percent("42") == 100 && Config.percent("77") == 77 && Config.percent("x") == 100, "unknown percents load as 100");
		} finally {
			Config.renderScale = saved;
		}
	}

	private static void check(boolean ok, String what) {
		if (!ok) throw new IllegalStateException("RenderScale self-check failed: " + what);
	}
}
