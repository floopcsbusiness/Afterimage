package dev.framewarp;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import static org.lwjgl.opengl.EXTMemoryObject.*;
import static org.lwjgl.opengl.EXTMemoryObjectWin32.*;
import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.EXTSemaphoreWin32.*;
import static org.lwjgl.opengl.GL33C.*;
import static org.lwjgl.opengl.GL43C.glCopyImageSubData;

/**
 * Warps the finished world image to the newest mouse camera, just before the hand and HUD are drawn.
 * Called from GameRendererMixin. All of it runs on the render thread with the GL context current.
 */
public final class FrameWarp {
	static final Logger LOG = LoggerFactory.getLogger("framewarp");
	private static final float DEG = (float) (Math.PI / 180.0);

	private static boolean broken, warpOk;  // warpOk: NVIDIA Frame Warp came up; the rest runs without it
	private static Bridge bridge;
	private static int width, height;
	private static int colorTex, depthTex, outputTex, maskTex, depthFbo, semaphore, program, vao;
	private static final int[] memObjects = new int[4];
	private static long fenceValue = 1;

	private static final float[] proj = new float[16], renderedView = new float[16], targetView = new float[16];
	private static final Matrix4f tmp = new Matrix4f();
	private static final int[] LAYOUTS = {GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT};

	// The warp queued at the end of the last world frame, waiting for the next frame's camera.
	private static boolean pending;
	private static float pendingYRot, pendingXRot;
	private static final Matrix4f pendingView = new Matrix4f();

	// Log, written every 5 s.
	private static long logStart, lastTimeouts;
	private static int frames, skipped, latched;
	private static double sumTurnDeg;

	private FrameWarp() {}

	static void projection(float[] out) {
		System.arraycopy(proj, 0, out, 0, 16);
		out[0] *= Overscan.scale();  // the shown, cropped view: undo the overscan widening
		out[5] *= Overscan.scale();
	}

	/** Projection the world was rendered with (bobbing included). */
	public static void captureProjection(Matrix4f p) {
		p.get(proj);
	}

	/**
	 * Right after Minecraft turned the player by the mouse input of the new frame (MinecraftMixin). Gives the warp
	 * queued for the previous frame this newer camera, so that frame is shown as seen from it.
	 */
	public static void onInputApplied() {
		if (!pending) return;
		pending = false;
		boolean newer = false;
		try {
			Minecraft mc = Minecraft.getInstance();
			var player = mc.player;
			// Only plain first-person mouse look maps onto a camera rotation; otherwise release the warp unmoved.
			if (player == null || player.isPassenger() || !mc.options.getCameraType().isFirstPerson()) {
				pendingView.get(targetView);
			} else {
				float yRot = player.getYRot(), xRot = player.getXRot();
				// Swap the yaw/pitch part of the rendered camera for the newer one and keep anything else in it, such
				// as the view bobbing Iris moves into this matrix: target = rendered * R(old) * R(new)^-1.
				tmp.set(pendingView).rotate(cameraRotation(pendingYRot, pendingXRot)).rotate(cameraRotation(yRot, xRot).conjugate());
				tmp.get(targetView);
				sumTurnDeg += Math.hypot(yRot - pendingYRot, xRot - pendingXRot);
				newer = true;
			}
			if (bridge.latch(targetView, proj)) latched++;
			else newer = false;  // the watchdog already released it with the old camera
		} catch (RuntimeException e) {
			broken = true;
			LOG.error("Frame Warp disabled for this session", e);
		} finally {
			LatencyMeter.onLatched(newer);
		}
	}

	/** The world is drawn into the main target, the hand and HUD are not yet. */
	public static void onWorldDone(CameraRenderState cam) {
		Minecraft mc = Minecraft.getInstance();
		pollToggle(mc);
		if (broken) return;
		try {
			RenderTarget main = mc.gameRenderer.mainRenderTarget();
			if (bridge == null) start();
			if (main.width != width || main.height != height) resize(main.width, main.height);
			warp(mc, cam, main);
			// After the crop: frame generation sees the depth of the image that is shown.
			if (Overscan.scale() != 1) Overscan.cropDepth(((GlTexture) main.getDepthTexture()).glId(), width, height);
			FrameGen.onWorldDone(bridge, cam, main);
		} catch (RuntimeException e) {
			broken = true;
			LOG.error("Frame Warp disabled for this session", e);
		}
	}

	private static void warp(Minecraft mc, CameraRenderState cam, RenderTarget main) {
		{
			if (!Config.warp || !warpOk) {
				skipped++;  // counted so the log shows the frame rate with the warp off too
				logEvery5s();
				return;
			}

			// Third person orbits the player, so a mouse turn is not a camera rotation there.
			if (!mc.options.getCameraType().isFirstPerson()) {
				skipped++;
				logEvery5s();
				return;
			}
			cam.viewRotationMatrix.get(renderedView);

			int mainColor = ((GlTexture) main.getColorTexture()).glId();
			int mainDepth = ((GlTexture) main.getDepthTexture()).glId();
			glCopyImageSubData(mainColor, GL_TEXTURE_2D, 0, 0, 0, 0, colorTex, GL_TEXTURE_2D, 0, 0, 0, 0, width, height, 1);
			// With a shader pack the hand is already in the image; Iris keeps a depth copy without it.
			int[] hand = IrisHook.handMaskDepthTextures();
			fullscreenPass(depthFbo, program, mainDepth, hand != null ? hand[0] : mainDepth, hand != null ? hand[1] : mainDepth);

			long signal = fenceValue, done = fenceValue + 1;
			fenceValue += 2;
			glSemaphoreParameterui64EXT(semaphore, GL_D3D12_FENCE_VALUE_EXT, signal);
			glSignalSemaphoreEXT(semaphore, new int[0], new int[]{colorTex, depthTex, outputTex, maskTex}, LAYOUTS);
			glFlush();  // get the world to the GPU now, not at the swap

			// Queue the warp without a camera. The GPU runs it once onInputApplied, at the start of the next frame,
			// hands it the camera Minecraft computes from the newest mouse input. The CPU never waits here.
			if (!bridge.begin(signal, done, renderedView, proj)) LOG.warn("warp failed: {}", bridge.status());
			LatencyMeter.onWarpQueued();
			pendingView.set(cam.viewRotationMatrix);
			pendingYRot = cam.yRot;
			pendingXRot = cam.xRot;
			pending = true;

			glSemaphoreParameterui64EXT(semaphore, GL_D3D12_FENCE_VALUE_EXT, done);
			glWaitSemaphoreEXT(semaphore, new int[0], new int[]{colorTex, depthTex, outputTex, maskTex}, LAYOUTS);
			if (Overscan.scale() != 1) Overscan.cropColor(outputTex, mainColor, width, height);
			else glCopyImageSubData(outputTex, GL_TEXTURE_2D, 0, 0, 0, 0, mainColor, GL_TEXTURE_2D, 0, 0, 0, 0, width, height, 1);

			frames++;
			logEvery5s();
		}
	}

	/** Camera orientation exactly as Camera.setRotation builds it; the view matrix is its inverse. */
	static Quaternionf cameraRotation(float yRot, float xRot) {
		return new Quaternionf().rotationYXZ((float) Math.PI - yRot * DEG, -xRot * DEG, 0f);
	}

	private static void pollToggle(Minecraft mc) {
		if (Keys.WARP.consumeClick()) {
			Config.warp = !Config.warp;
			Config.save();
			LOG.info("Frame Warp {}", Config.warp ? "on" : "off");
			mc.gui.hud.setOverlayMessage(Component.literal("Frame Warp: " + (broken ? "failed, see log" : bridge != null && !warpOk ? "unavailable (needs an NVIDIA RTX GPU and THE FINALS' files)" : Config.warp ? "on" : "off")), false);
		}
		if (Keys.OVERLAY.consumeClick()) {
			Config.overlay = !Config.overlay;
			Config.save();
		}
	}

	static boolean unavailable() {
		return bridge != null && !warpOk;
	}

	static boolean enabled() {
		return Config.warp && !broken && warpOk;
	}

	private static void logEvery5s() {
		long now = System.nanoTime();
		if (logStart == 0) logStart = now;
		if (now - logStart < 5_000_000_000L) return;
		long timeouts = bridge != null ? bridge.timeouts() : 0;
		LOG.info("warp {}: {} fps, {} frames not warped, {} latched, {} released by the watchdog, avg late turn {} deg, input latency on {} ms / off {} ms",
				Config.warp ? "on" : "off", (frames + skipped) / 5, skipped, latched, timeouts - lastTimeouts,
				String.format("%.3f", sumTurnDeg / Math.max(latched, 1)),
				String.format("%.1f", LatencyMeter.latOn), String.format("%.1f", LatencyMeter.latOff));
		lastTimeouts = timeouts;
		logStart = now;
		frames = skipped = latched = 0;
		sumTurnDeg = 0;
	}

	/** The bridge once the shared fence is imported into GL (the first warped frame), else null. */
	static Bridge readyBridge() {
		return !broken && width != 0 ? bridge : null;
	}

	static int semaphore() {
		return semaphore;
	}

	/** Two fence values: GL signals the first, the bridge signals the second when done. */
	static long nextFence() {
		long v = fenceValue;
		fenceValue += 2;
		return v;
	}

	/** Memory object of the last importShared call, for the caller to delete. */
	static int lastMem;

	static int importShared(long handle, long size, int format, int w, int h) {
		return importTexture(handle, size, format, w, h, -1);
	}

	private static void start() {
		GLCapabilities caps = GL.getCapabilities();
		if (!caps.GL_EXT_memory_object_win32 || !caps.GL_EXT_semaphore_win32 || !caps.GL_ARB_copy_image)
			throw new IllegalStateException("GPU driver lacks GL_EXT_memory_object_win32 / GL_EXT_semaphore_win32 / copy_image");
		Path dll, latewarpDir;
		try {
			dll = Setup.bridgeDll();
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e.getMessage(), e);
		}
		try {
			latewarpDir = Setup.latewarpDir();
		} catch (java.io.IOException e) {
			// No NVIDIA files: no Frame Warp and no DLSS, but FSR frame generation and low latency still run.
			LOG.warn("Frame Warp and DLSS unavailable: {}", e.getMessage());
			latewarpDir = null;
		}
		byte[] luid = new byte[8];
		try (MemoryStack s = MemoryStack.stackPush()) {
			ByteBuffer b = s.malloc(8);
			org.lwjgl.opengl.EXTMemoryObject.glGetUnsignedBytevEXT(org.lwjgl.opengl.EXTMemoryObjectWin32.GL_DEVICE_LUID_EXT, b);
			b.get(luid);
		}
		bridge = new Bridge(dll);
		if (Present.ON && latewarpDir != null && !Config.startWithFsr()) bridge.streamlineEnable(latewarpDir);  // THE FINALS keeps Streamline next to the warp DLL
		if (Present.ON) bridge.fsrEnable(dll.getParent());  // AMD's FSR DLLs sit next to fwbridge.dll; used when Streamline isn't
		bridge.init(latewarpDir, FabricLoader.getInstance().getGameDir().resolve("framewarp"), luid);
		semaphore = glGenSemaphoresEXT();
		program = depthProgram();
		if (vao == 0) vao = glGenVertexArrays();
		warpOk = bridge.warpAvailable();
		// DLSS can never run here (no NVIDIA files, or not an NVIDIA GPU): switch the choice to FSR once.
		if ((latewarpDir == null || !Gpu.isNvidia(bridge.gpuVendor())) && Config.fgMode == Config.FgMode.DLSS) {
			Config.setFgMode(Config.FgMode.FSR);
			Config.save();
			LOG.info("DLSS unavailable on this PC: frame generation set to AMD FSR 3.1");
		}
		LOG.info("Bridge {}. Frame Warp {}", bridge.status(), warpOk ? "ready (toggle key in Controls, default F8)" : "unavailable");
		LOG.info("GPU vendor 0x{}, AMD Anti-Lag 2 {}", Integer.toHexString(bridge.gpuVendor()), bridge.antiLag2() ? "on" : "not available");
		if (warpOk) Minecraft.getInstance().gui.hud.setOverlayMessage(Component.literal("Frame Warp: on (" + Keys.WARP.getTranslatedKeyMessage().getString() + " toggles)"), false);
	}

	private static void resize(int w, int h) {
		glFinish();  // GL must be done with the old textures
		if (depthFbo != 0) glDeleteFramebuffers(depthFbo);
		if (colorTex != 0) glDeleteTextures(new int[]{colorTex, depthTex, outputTex, maskTex});
		for (int m : memObjects) if (m != 0) glDeleteMemoryObjectsEXT(m);
		Bridge.Shared sh = bridge.resize(w, h);
		colorTex = importTexture(sh.color(), sh.colorSize(), GL_RGBA8, w, h, 0);
		depthTex = importTexture(sh.depth(), sh.depthSize(), GL_R32F, w, h, 1);
		outputTex = importTexture(sh.output(), sh.outputSize(), GL_RGBA8, w, h, 2);
		maskTex = importTexture(sh.mask(), sh.maskSize(), GL_R8, w, h, 3);
		if (width == 0) glImportSemaphoreWin32HandleEXT(semaphore, GL_HANDLE_TYPE_D3D12_FENCE_EXT, sh.fence());

		int prevFbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
		depthFbo = glGenFramebuffers();
		glBindFramebuffer(GL_DRAW_FRAMEBUFFER, depthFbo);
		glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, depthTex, 0);
		glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, maskTex, 0);
		glDrawBuffers(new int[]{GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
		int status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
		glBindFramebuffer(GL_DRAW_FRAMEBUFFER, prevFbo);
		if (status != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("depth framebuffer incomplete: " + status);
		int err = glGetError();
		if (err != GL_NO_ERROR) throw new IllegalStateException("GL error importing shared textures: " + err);
		width = w;
		height = h;
		LOG.info("shared textures {}x{}", w, h);
	}

	private static int importTexture(long handle, long size, int format, int w, int h, int slot) {
		int mem = glCreateMemoryObjectsEXT();
		glMemoryObjectParameterivEXT(mem, GL_DEDICATED_MEMORY_OBJECT_EXT, new int[]{GL_TRUE});
		glImportMemoryWin32HandleEXT(mem, size, GL_HANDLE_TYPE_D3D12_RESOURCE_EXT, handle);
		int prev = glGetInteger(GL_TEXTURE_BINDING_2D);
		int tex = glGenTextures();
		glBindTexture(GL_TEXTURE_2D, tex);
		glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_TILING_EXT, GL_OPTIMAL_TILING_EXT);
		glTexStorageMem2DEXT(GL_TEXTURE_2D, 1, format, w, h, mem, 0);
		glBindTexture(GL_TEXTURE_2D, prev);
		if (slot >= 0) memObjects[slot] = mem;
		else lastMem = mem;
		return tex;
	}

	/**
	 * One fullscreen triangle writes the shared depth (R32F) and the no-warp mask (R8: 1 where the hand is, i.e. where
	 * the depth with the hand differs from the depth without it). Restores all GL state it touches.
	 */
	/** Draws one fullscreen triangle with prog into fbo, textures on units 0-2, and restores the GL state it touched. */
	static void fullscreenPass(int targetFbo, int prog0, int mainDepth, int withHandDepth, int noHandDepth) {
		fullscreenPass(targetFbo, prog0, width, height, mainDepth, withHandDepth, noHandDepth);
	}

	/** Sampler for unit 0 during the next fullscreenPass only (0 = the texture's own state). */
	static int unit0Sampler;

	/** One fullscreen triangle into targetFbo at w x h with textures on units 0-2; GL state is restored after. */
	static void fullscreenPass(int targetFbo, int prog0, int w, int h, int mainDepth, int withHandDepth, int noHandDepth) {
		if (vao == 0) vao = glGenVertexArrays();  // Render Scale can run before Frame Warp starts
		int fbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), prog = glGetInteger(GL_CURRENT_PROGRAM), va = glGetInteger(GL_VERTEX_ARRAY_BINDING);
		int unit = glGetInteger(GL_ACTIVE_TEXTURE);
		int[] vp = new int[4];
		glGetIntegerv(GL_VIEWPORT, vp);
		boolean depthTest = glIsEnabled(GL_DEPTH_TEST), blend = glIsEnabled(GL_BLEND), cull = glIsEnabled(GL_CULL_FACE), scissor = glIsEnabled(GL_SCISSOR_TEST);
		boolean[] colorMask = new boolean[4];
		try (MemoryStack s = MemoryStack.stackPush()) {
			ByteBuffer m = s.malloc(4);
			glGetBooleanv(GL_COLOR_WRITEMASK, m);
			for (int i = 0; i < 4; i++) colorMask[i] = m.get(i) != 0;
		}
		glActiveTexture(GL_TEXTURE2);
		int tex2 = glGetInteger(GL_TEXTURE_BINDING_2D), sampler2 = glGetInteger(GL_SAMPLER_BINDING);
		glActiveTexture(GL_TEXTURE1);
		int tex1 = glGetInteger(GL_TEXTURE_BINDING_2D), sampler1 = glGetInteger(GL_SAMPLER_BINDING);
		glActiveTexture(GL_TEXTURE0);
		int tex0 = glGetInteger(GL_TEXTURE_BINDING_2D), sampler0 = glGetInteger(GL_SAMPLER_BINDING);

		glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFbo);
		glViewport(0, 0, w, h);
		glDisable(GL_DEPTH_TEST);
		glDisable(GL_BLEND);
		glDisable(GL_CULL_FACE);
		glDisable(GL_SCISSOR_TEST);
		glColorMask(true, true, true, true);
		glUseProgram(prog0);
		glBindVertexArray(vao);
		glBindTexture(GL_TEXTURE_2D, mainDepth);
		glBindSampler(0, unit0Sampler);
		glActiveTexture(GL_TEXTURE1);
		glBindTexture(GL_TEXTURE_2D, withHandDepth);
		glBindSampler(1, 0);
		glActiveTexture(GL_TEXTURE2);
		glBindTexture(GL_TEXTURE_2D, noHandDepth);
		glBindSampler(2, 0);
		glDrawArrays(GL_TRIANGLES, 0, 3);

		glBindSampler(2, sampler2);
		glBindTexture(GL_TEXTURE_2D, tex2);
		glActiveTexture(GL_TEXTURE1);
		glBindSampler(1, sampler1);
		glBindTexture(GL_TEXTURE_2D, tex1);
		glActiveTexture(GL_TEXTURE0);
		glBindSampler(0, sampler0);
		glBindTexture(GL_TEXTURE_2D, tex0);
		glActiveTexture(unit);
		glBindVertexArray(va);
		glUseProgram(prog);
		glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3]);
		if (scissor) glEnable(GL_SCISSOR_TEST);
		if (cull) glEnable(GL_CULL_FACE);
		if (blend) glEnable(GL_BLEND);
		if (depthTest) glEnable(GL_DEPTH_TEST);
		glViewport(vp[0], vp[1], vp[2], vp[3]);
		glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
	}

	private static int depthProgram() {
		int vs = shader(GL_VERTEX_SHADER, """
				#version 330 core
				void main() {
				    vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
				    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
				}""");
		int fs = shader(GL_FRAGMENT_SHADER, """
				#version 330 core
				uniform sampler2D depthTex;
				uniform sampler2D withHandDepthTex;
				uniform sampler2D noHandDepthTex;
				layout(location = 0) out vec4 outDepth;
				layout(location = 1) out vec4 outMask;
				void main() {
				    ivec2 p = ivec2(gl_FragCoord.xy);
				    float d = texelFetch(depthTex, p, 0).r;
				    outDepth = vec4(d, 0.0, 0.0, 1.0);
				    bool hand = texelFetch(withHandDepthTex, p, 0).r != texelFetch(noHandDepthTex, p, 0).r;
				    outMask = vec4(hand ? 1.0 : 0.0, 0.0, 0.0, 1.0);
				}""");
		int p = glCreateProgram();
		glAttachShader(p, vs);
		glAttachShader(p, fs);
		glLinkProgram(p);
		glDeleteShader(vs);
		glDeleteShader(fs);
		if (glGetProgrami(p, GL_LINK_STATUS) != GL_TRUE) throw new IllegalStateException("depth copy shader: " + glGetProgramInfoLog(p));
		int prev = glGetInteger(GL_CURRENT_PROGRAM);
		glUseProgram(p);
		glUniform1i(glGetUniformLocation(p, "depthTex"), 0);
		glUniform1i(glGetUniformLocation(p, "withHandDepthTex"), 1);
		glUniform1i(glGetUniformLocation(p, "noHandDepthTex"), 2);
		glUseProgram(prev);
		return p;
	}

	static int shader(int type, String src) {
		int s = glCreateShader(type);
		glShaderSource(s, src);
		glCompileShader(s);
		if (glGetShaderi(s, GL_COMPILE_STATUS) != GL_TRUE) throw new IllegalStateException("shader: " + glGetShaderInfoLog(s));
		return s;
	}
}
