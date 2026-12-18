package dev.framewarp;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;

import static org.lwjgl.opengl.EXTMemoryObject.glDeleteMemoryObjectsEXT;
import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.GL45C.*;

/**
 * FG1: shows Minecraft's finished frame (HUD included) through the bridge's D3D12 swap chain instead of GL's
 * SwapBuffers, so DLSS Frame Generation can later sit in that present. Opt-in: -Dframewarp.d3dPresent=true.
 */
public final class Present {
	// On by default (frame generation needs it); -Dframewarp.d3dPresent=false falls back to OpenGL presenting.
	static final boolean ON = !"false".equals(System.getProperty("framewarp.d3dPresent"));
	private static boolean active, failed;
	private static int tex, readFbo, drawFbo, w, h;
	private static int mem;
	private static long prevSync;

	static boolean active() {
		return active;
	}

	private Present() {}

	/** GlSurface.blitFromTexture. True if the frame was presented here and the GL blit and swap must be skipped. */
	public static boolean onPresentFrame() {
		if (!ON || failed) return active;
		Bridge bridge = FrameWarp.readyBridge();
		if (bridge == null) return active;  // GL presents until the bridge is up (menus before the first world)
		Minecraft mc = Minecraft.getInstance();
		RenderTarget main = mc.gameRenderer.mainRenderTarget();
		try {
			if (main.width == 0 || main.height == 0) return active;  // minimized
			if (!active || main.width != w || main.height != h) setup(bridge, mc, main.width, main.height);

			// Blit the finished frame into the shared texture, upside down: D3D reads rows top-down.
			glNamedFramebufferTexture(readFbo, GL_COLOR_ATTACHMENT0, ((GlTexture) main.getColorTexture()).glId(), 0);
			// Blits obey scissor, and screens like Sodium's settings leave it on: the copy would keep stale pixels.
			boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
			glDisable(GL_SCISSOR_TEST);
			glBlitNamedFramebuffer(readFbo, drawFbo, 0, 0, w, h, 0, h, w, 0, GL_COLOR_BUFFER_BIT, GL_NEAREST);
			if (scissor) glEnable(GL_SCISSOR_TEST);
			long signal = FrameWarp.nextFence();
			int sem = FrameWarp.semaphore();
			glSemaphoreParameterui64EXT(sem, org.lwjgl.opengl.EXTSemaphoreWin32.GL_D3D12_FENCE_VALUE_EXT, signal);
			int[] texs = FrameGen.withInputs(tex);
			glSignalSemaphoreEXT(sem, new int[0], texs, layouts(texs.length));
			glFlush();
			if (!bridge.present(signal, signal + 1, mc.options.enableVsync().get() ? 1 : 0))
				FrameWarp.LOG.warn("present failed: {}", bridge.status());
			// GL work after this waits on the GPU until the bridge has copied the texture out.
			glSemaphoreParameterui64EXT(sem, org.lwjgl.opengl.EXTSemaphoreWin32.GL_D3D12_FENCE_VALUE_EXT, signal + 1);
			glWaitSemaphoreEXT(sem, new int[0], texs, layouts(texs.length));
			// Without SDL_GL_SwapWindow nothing stops the CPU racing ahead of the GPU: fast menu frames queued so much GPU
			// work that closing a menu stalled up to 1.5 s and Streamline's fence waits timed out (crash). Stay 1 frame ahead.
			long sync = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
			if (prevSync != 0) {
				glClientWaitSync(prevSync, GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000_000L);
				glDeleteSync(prevSync);
			}
			prevSync = sync;
			return true;
		} catch (RuntimeException e) {
			// shortcut: once the D3D12 swap chain owns the window GL presents no longer show; a failure after that
			// leaves the window frozen. Recreating the GL window is the fix if this ever happens.
			failed = true;
			FrameWarp.LOG.error("D3D12 present disabled", e);
			return active;
		}
	}

	private static int[] layouts(int n) {
		int[] l = new int[n];
		java.util.Arrays.fill(l, GL_LAYOUT_GENERAL_EXT);
		return l;
	}

	private static void setup(Bridge bridge, Minecraft mc, int width, int height) {
		glFinish();  // the old texture may still be in use
		if (tex != 0) glDeleteTextures(tex);
		if (mem != 0) glDeleteMemoryObjectsEXT(mem);
		long hwnd = active ? 0 : SDLProperties.SDL_GetPointerProperty(SDLVideo.SDL_GetWindowProperties(mc.getWindow().handle()), SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0);
		long[] t = bridge.presentTexture(hwnd, width, height);
		tex = FrameWarp.importShared(t[0], t[1], GL_RGBA8, width, height);
		mem = FrameWarp.lastMem;
		if (readFbo == 0) {
			readFbo = glCreateFramebuffers();
			drawFbo = glCreateFramebuffers();
		}
		glNamedFramebufferTexture(drawFbo, GL_COLOR_ATTACHMENT0, tex, 0);
		w = width;
		h = height;
		active = true;
		FrameWarp.LOG.info("presenting through D3D12 at {}x{}", width, height);
	}
}
