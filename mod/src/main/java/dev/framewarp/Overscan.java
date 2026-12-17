package dev.framewarp;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;

import static org.lwjgl.opengl.GL45C.*;

/**
 * The world is rendered with a wider field of view than shown, so a big late turn by the warp reveals real pixels at
 * the screen edges instead of NVIDIA's dithered smear. After the warp the middle is cropped back to the normal view.
 * Costs sharpness (the same pixels cover the wider view), so the margin follows the turn speed: none when still, up to
 * the setting on fast turns, when the softness is hidden by the motion.
 */
public final class Overscan {
	private static float k = 1;  // this frame: how much wider (1 = off), decided when Minecraft computes the FOV
	private static float lastYRot, lastXRot;
	private static boolean haveLast;
	private static int readFbo, drawFbo, tmpDepth, tmpW, tmpH;

	private Overscan() {}

	/** From Camera.calculateFov, once per frame before the world renders. */
	public static float widenWorldFov(float fov, float yRot, float xRot) {
		Minecraft mc = Minecraft.getInstance();
		float dy = Math.abs(Mth.wrapDegrees(yRot - lastYRot)), dx = Math.abs(xRot - lastXRot);
		boolean turned = haveLast;
		lastYRot = yRot;
		lastXRot = xRot;
		haveLast = true;
		if (Config.overscan <= 0 || !FrameWarp.enabled() || !mc.options.getCameraType().isFirstPerson() || !turned) {
			k = 1;
			return fov;
		}
		// The warp turns the image by about one frame of mouse movement; last frame's turn predicts this one's.
		double halfV = Math.toRadians(fov) / 2, aspect = (double) mc.getWindow().getWidth() / Math.max(1, mc.getWindow().getHeight());
		double halfH = Math.atan(aspect * Math.tan(halfV)), margin = 1.25;  // 25% safety for acceleration
		double need = Math.max(needed(halfH, Math.toRadians(dy) * margin), needed(halfV, Math.toRadians(dx) * margin));
		float target = (float) Math.min(need, 1 + Config.overscan / 100.0);
		k = target >= k ? target : Math.max(target, k - (k - 1) * 0.15f);  // grow at once, shrink over a few frames
		return widen(fov);
	}

	/** Widening that keeps a half-angle of `half` covered after the view turns by `turn` (radians). */
	private static double needed(double half, double turn) {
		return half + turn >= Math.PI / 2 - 0.01 ? Double.MAX_VALUE : Math.tan(half + turn) / Math.tan(half);
	}

	/** From Camera.calculateHudFov: with a shader pack the hand is drawn into the world image and gets cropped too. */
	public static float widenHandFov(float fov) {
		return IrisHook.handMaskDepthTextures() != null ? widen(fov) : fov;
	}

	private static float widen(float fov) {
		return k == 1 ? fov : (float) Math.toDegrees(2 * Math.atan(k * Math.tan(Math.toRadians(fov) / 2)));
	}

	static float scale() {
		return k;
	}

	/** Copies the middle 1/k of src (RGBA) over the whole of dst, stretched. */
	static void cropColor(int src, int dst, int w, int h) {
		blit(src, dst, w, h, GL_COLOR_ATTACHMENT0, GL_COLOR_BUFFER_BIT, GL_LINEAR);
	}

	/** Crops a depth texture in place, so frame generation's depth matches the cropped image. */
	static void cropDepth(int depth, int w, int h) {
		if (tmpDepth == 0 || tmpW != w || tmpH != h) {
			if (tmpDepth != 0) glDeleteTextures(tmpDepth);
			tmpDepth = glCreateTextures(GL_TEXTURE_2D);
			glTextureStorage2D(tmpDepth, 1, glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_INTERNAL_FORMAT), w, h);
			tmpW = w;
			tmpH = h;
		}
		glCopyImageSubData(depth, GL_TEXTURE_2D, 0, 0, 0, 0, tmpDepth, GL_TEXTURE_2D, 0, 0, 0, 0, w, h, 1);
		blit(tmpDepth, depth, w, h, GL_DEPTH_ATTACHMENT, GL_DEPTH_BUFFER_BIT, GL_NEAREST);
	}

	private static void blit(int src, int dst, int w, int h, int attachment, int mask, int filter) {
		if (readFbo == 0) {
			readFbo = glCreateFramebuffers();
			drawFbo = glCreateFramebuffers();
		}
		glNamedFramebufferTexture(readFbo, GL_COLOR_ATTACHMENT0, 0, 0);
		glNamedFramebufferTexture(readFbo, GL_DEPTH_ATTACHMENT, 0, 0);
		glNamedFramebufferTexture(drawFbo, GL_COLOR_ATTACHMENT0, 0, 0);
		glNamedFramebufferTexture(drawFbo, GL_DEPTH_ATTACHMENT, 0, 0);
		glNamedFramebufferTexture(readFbo, attachment, src, 0);
		glNamedFramebufferTexture(drawFbo, attachment, dst, 0);
		float cw = w / k, ch = h / k;
		int x0 = Math.round((w - cw) / 2), y0 = Math.round((h - ch) / 2);
		boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
		glDisable(GL_SCISSOR_TEST);
		glBlitNamedFramebuffer(readFbo, drawFbo, x0, y0, w - x0, h - y0, 0, 0, w, h, mask, filter);
		if (scissor) glEnable(GL_SCISSOR_TEST);
	}
}
