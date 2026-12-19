package dev.framewarp;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.framewarp.mixin.GameRendererAccessor;
import net.minecraft.client.Minecraft;

import static org.lwjgl.opengl.GL45C.*;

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

	private static RenderTarget display;  // full window size; null while off
	private static boolean swapped;       // GameRenderer.mainRenderTarget currently points at display
	private static int fullW, readFbo, drawFbo;

	/** GameRenderer.render head: the world renders into the scaled target; rebuild targets if the setting changed. */
	public static void frameStart() {
		Minecraft mc = Minecraft.getInstance();
		swapBack(mc);
		var win = mc.gameRenderer.gameRenderState().windowRenderState;  // what GameRenderer.render compares against
		int w = win.width, h = win.height;
		if (w <= 0 || h <= 0) return;  // minimized
		RenderTarget main = mc.gameRenderer.mainRenderTarget();
		boolean want = on() ? main.width != scaled(w) || main.height != scaled(h) || display == null || display.width != w || display.height != h
				: display != null || main.width != w || main.height != h;
		if (want) mc.gameRenderer.resize(w, h);  // runs through onResizeWidth/Height
	}

	/** Before the GUI's depth clear: upscale the world into the display target and point the GUI and present at it. */
	public static void beforeGui() {
		if (!on() || display == null || swapped) return;
		Minecraft mc = Minecraft.getInstance();
		RenderTarget world = mc.gameRenderer.mainRenderTarget();
		if (readFbo == 0) {
			readFbo = glCreateFramebuffers();
			drawFbo = glCreateFramebuffers();
		}
		glNamedFramebufferTexture(readFbo, GL_COLOR_ATTACHMENT0, ((GlTexture) world.getColorTexture()).glId(), 0);
		glNamedFramebufferTexture(drawFbo, GL_COLOR_ATTACHMENT0, ((GlTexture) display.getColorTexture()).glId(), 0);
		boolean scissor = glIsEnabled(GL_SCISSOR_TEST);  // blits obey scissor; some screens leave it on
		glDisable(GL_SCISSOR_TEST);
		glBlitNamedFramebuffer(readFbo, drawFbo, 0, 0, world.width, world.height, 0, 0, display.width, display.height, GL_COLOR_BUFFER_BIT, GL_LINEAR);
		if (scissor) glEnable(GL_SCISSOR_TEST);
		worldTarget = world;
		((GameRendererAccessor) mc.gameRenderer).framewarp$setMainRenderTarget(display);
		swapped = true;
	}

	private static RenderTarget worldTarget;

	private static void swapBack(Minecraft mc) {
		if (!swapped) return;
		((GameRendererAccessor) mc.gameRenderer).framewarp$setMainRenderTarget(worldTarget);
		swapped = false;
	}

	/** GameRenderer.render's per-frame "window size != main target size" check: compare against the scaled size. */
	public static int expectedMainSize(int windowSize) {
		return on() ? scaled(windowSize) : windowSize;
	}

	/** GameRenderer.resize width argument: remembered for the display target, scaled for the world targets. */
	public static int onResizeWidth(int w) {
		swapBack(Minecraft.getInstance());  // resize the world target, never the display one
		fullW = w;
		return on() ? scaled(w) : w;
	}

	public static int onResizeHeight(int h) {
		if (on()) {
			if (display == null) display = new MainTarget(fullW, h);
			else if (display.width != fullW || display.height != h) display.resize(fullW, h);
		} else if (display != null) {
			display.destroyBuffers();
			display = null;
		}
		return on() ? scaled(h) : h;
	}

	/** The full-size target while Render Scale is on and the GUI is drawing, else null. */
	static RenderTarget displayTarget() {
		return display;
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
