package dev.framewarp;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import static org.lwjgl.opengl.EXTMemoryObject.glDeleteMemoryObjectsEXT;
import static org.lwjgl.opengl.GL45C.*;

/**
 * FG2: DLSS Frame Generation inputs. After the world pass: window depth and camera-only motion vectors (from depth and
 * last frame's camera), written top-down like the present texture. Before the HUD: the frame without HUD. The bridge
 * tags them at present. F7 toggles. Needs the D3D12 present path (Present) and Streamline from THE FINALS.
 */
public final class FrameGen {
	private static boolean active;
	private static int applied;  // frames generated per rendered frame as last sent to Streamline
	private static int depthTex, mvecTex, hudlessTex, fbo, readFbo, program, w, h;
	private static final int[] mems = new int[3];
	private static final int[] EMPTY = {};

	private static boolean havePrev;
	private static Vec3 prevPos;
	private static final Matrix4f prevView = new Matrix4f(), prevProj = new Matrix4f();
	private static final Matrix4f proj = new Matrix4f(), view = new Matrix4f(), t1 = new Matrix4f(), t2 = new Matrix4f();
	private static final float[] proj16 = new float[16], consts = new float[73];
	// GL clip (y up, z in [-1,1]) to D3D clip of the top-down image (y down, z in [0,1]).
	private static final Matrix4f GL_TO_D3D = new Matrix4f().scale(1, -1, 1);  // 26.3 clip z is already 0..1 (reversed): only Y flips
	// shortcut: assumes GL_ARB_clip_control (always on NVIDIA), revisit if this ever runs without it
	private static final Matrix4f D3D_TO_GL = new Matrix4f(GL_TO_D3D).invert();

	// Overlay numbers, refreshed once a second.
	static int status = -1;
	static double shownFps;
	private static long statStart;

	private FrameGen() {}

	static boolean on() {
		return active;
	}

	/** For the settings screen: whether frame generation can run, and the highest multiplier this GPU supports. */
	static boolean available() {
		Bridge b = FrameWarp.readyBridge();
		return b != null && Present.active() && b.fgAvailable();
	}

	static String modeName(Config.FgMode m) {
		return switch (m) {
			case OFF -> "OFF";
			case DLSS -> "DLSS Framegen";
			case FSR -> "AMD FSR 3.1";
		};
	}

	/** Why this mode can't run right now (null if it can). The bridge loads one backend at startup. */
	static String blockedReason(Config.FgMode m) {
		if (m == Config.FgMode.OFF) return null;
		Bridge b = FrameWarp.readyBridge();
		if (b == null || !Present.active()) return "not running yet (needs the D3D12 present path, see the log)";
		Gpu running = Gpu.fromBackend(b.fgBackend());
		if (running == (m == Config.FgMode.DLSS ? Gpu.DLSS : Gpu.FSR)) return null;
		if (m == Config.FgMode.DLSS && running == Gpu.FSR && !Config.startWithFsr())
			return "DLSS is unavailable on this GPU (needs an RTX 40 or newer and THE FINALS' files). Pick AMD FSR 3.1";
		return "restart Minecraft to switch to " + modeName(m);
	}

	/** "DLSS" or "FSR" for the running backend, "" when none. */
	static String backend() {
		Bridge b = FrameWarp.readyBridge();
		return b != null ? Gpu.fromBackend(b.fgBackend()).label() : "";
	}

	static int maxMultiplier() {
		Bridge b = FrameWarp.readyBridge();
		return b != null && b.fgAvailable() ? b.fgMax() + 1 : 2;
	}

	/** Present's texture plus the FG inputs, for the semaphore signal and wait. */
	static int[] withInputs(int presentTex) {
		return active && depthTex != 0 ? new int[]{presentTex, depthTex, mvecTex, hudlessTex} : new int[]{presentTex};
	}

	/** Start of runTick (MinecraftMixin): Reflex sleep and the new frame's markers. */
	public static void onFrameBegin() {
		Bridge b = FrameWarp.readyBridge();
		if (b == null || !Present.active()) return;
		b.lowLatency(Config.lowLatency);  // no-op unless it changed
		b.frameBegin();
	}

	static String latencyName() {
		Bridge b = FrameWarp.readyBridge();
		if (!Config.lowLatency) return "OFF";
		if (b == null || !Present.active()) return "--";
		return switch (b.latencyMode()) {
			case 1 -> "NVIDIA Reflex";
			case 2 -> "NVIDIA Reflex (NVAPI)";
			case 3 -> "AMD Anti-Lag 2";
			default -> "max 1 frame queued";  // Present always caps the queue; Frame Warp's latch rules out a tighter wait
		};
	}

	/** After the mouse input is applied: simulation done, rendering starts. */
	public static void onRenderStart() {
		Bridge b = FrameWarp.readyBridge();
		if (b != null && Present.active()) b.frameRenderStart();
	}

	static void onWorldDone(Bridge bridge, CameraRenderState cam, RenderTarget main) {
		Minecraft mc = Minecraft.getInstance();
		if (Keys.FRAME_GEN.consumeClick()) {
			Config.setFgMode(Config.fgMode == Config.FgMode.OFF ? Config.fgLast : Config.FgMode.OFF);
			Config.save();
			String why = blockedReason(Config.fgMode);
			mc.gui.hud.setOverlayMessage(Component.literal("Frame Generation: " + (Config.fgMode == Config.FgMode.OFF ? "off"
					: why != null ? why : modeName(Config.fgMode) + " " + Math.min(Config.multiplier, maxMultiplier()) + "x")), false);
		}

		// DLSS-G must be off in menus (NVIDIA's rule); the HUD-less image would be wrong there anyway.
		boolean want = Config.fgMode != Config.FgMode.OFF && blockedReason(Config.fgMode) == null && Present.active() && mc.gui.screen() == null;
		int frames = want ? Math.clamp(Config.multiplier - 1, 1, Math.max(1, bridge.fgMax())) : 0;
		if (frames != applied) {
			if (!bridge.fgSet(frames)) FrameWarp.LOG.warn("frame generation switch failed: {}", bridge.status());
			applied = frames;
			if (want != active) havePrev = false;
			active = want;
			FrameWarp.LOG.info("Frame Generation {}", want ? (frames + 1) + "x" : "off");
		}
		updateStats(bridge);
		if (!active) return;
		// With Render Scale the inputs are window-sized like the final image; depth is sampled up from the world target.
		RenderTarget out = RenderScale.on() && RenderScale.displayTarget() != null ? RenderScale.displayTarget() : main;
		if (out.width != w || out.height != h) setup(bridge, out.width, out.height);

		// Camera-relative matrices: this frame's camera sits at the origin, last frame's is offset by the move.
		FrameWarp.projection(proj16);
		proj.set(proj16);
		view.set(cam.viewRotationMatrix);
		Vec3 pos = cam.pos;
		boolean reset = !havePrev || prevPos.distanceToSqr(pos) > 16 * 16;
		Matrix4f clipToPrev = new Matrix4f();
		if (!reset) {
			Vec3 d = prevPos.subtract(pos);
			t1.set(prevProj).mul(prevView).translate((float) -d.x, (float) -d.y, (float) -d.z);  // prev view-projection
			t2.set(proj).mul(view).invert();                                                     // cur clip to world
			clipToPrev.set(t1).mul(t2);
		}

		// Motion vectors and depth, written top-down.
		int[] hand = IrisHook.handMaskDepthTextures();
		glProgramUniformMatrix4fv(program, glGetUniformLocation(program, "clipToPrev"), false, clipToPrev.get(new float[16]));
		glProgramUniform2f(program, glGetUniformLocation(program, "outPx"), w, h);
		glProgramUniform1f(program, glGetUniformLocation(program, "handScale"), hand != null ? Overscan.scale() : 1);
		int mainDepth = ((GlTexture) main.getDepthTexture()).glId();
		FrameWarp.fullscreenPass(fbo, program, w, h, mainDepth, hand != null ? hand[0] : mainDepth, hand != null ? hand[1] : mainDepth);

		// Constants in D3D clip space (row-vector bytes = JOML column-major bytes).
		Matrix4f viewToClip = new Matrix4f(GL_TO_D3D).mul(proj);
		Matrix4f clipToPrevD3d = new Matrix4f(GL_TO_D3D).mul(clipToPrev).mul(D3D_TO_GL);
		viewToClip.get(consts, 0);
		new Matrix4f(viewToClip).invert().get(consts, 16);
		clipToPrevD3d.get(consts, 32);
		new Matrix4f(clipToPrevD3d).invert().get(consts, 48);
		Matrix4f camToWorld = new Matrix4f(view).invert();
		putDir(camToWorld, 0, 1, 0, 64);
		putDir(camToWorld, 1, 0, 0, 67);
		putDir(camToWorld, 0, 0, -1, 70);
		float near = proj.m32() / (proj.m22() + 1), far = proj.m32() / proj.m22();  // reversed-Z, 0..1
		float fov = (float) (2 * Math.atan(1 / proj.m11())), aspect = proj.m11() / proj.m00();
		bridge.fgConstants(consts, near, far, fov, aspect, reset);

		prevView.set(view);
		prevProj.set(proj);
		prevPos = pos;
		havePrev = true;
	}

	/** Right before the GUI is drawn (GameRendererMixin): the frame without HUD, flipped to top-down rows. */
	public static void onBeforeGui() {
		if (!active || hudlessTex == 0) return;
		RenderTarget main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		if (main.width != w || main.height != h) return;
		glNamedFramebufferTexture(readFbo, GL_COLOR_ATTACHMENT0, ((GlTexture) main.getColorTexture()).glId(), 0);
		glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT2, hudlessTex, 0);
		glNamedFramebufferDrawBuffer(fbo, GL_COLOR_ATTACHMENT2);
		// Blits obey scissor, and screens like Sodium's settings leave it on: the copy would keep stale pixels.
		boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
		glDisable(GL_SCISSOR_TEST);
		glBlitNamedFramebuffer(readFbo, fbo, 0, 0, w, h, 0, h, w, 0, GL_COLOR_BUFFER_BIT, GL_NEAREST);
		if (scissor) glEnable(GL_SCISSOR_TEST);
		glNamedFramebufferDrawBuffers(fbo, new int[]{GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
	}

	private static void putDir(Matrix4f m, float x, float y, float z, int at) {
		Vector3f v = m.transformDirection(new Vector3f(x, y, z)).normalize();
		consts[at] = v.x;
		consts[at + 1] = v.y;
		consts[at + 2] = v.z;
	}

	private static void updateStats(Bridge bridge) {
		long now = System.nanoTime();
		if (statStart == 0) statStart = now;
		if (now - statStart < 1_000_000_000L) return;
		int[] st = bridge.fgState();
		status = st[0];
		shownFps = st[1] * 1e9 / (now - statStart);
		statStart = now;
	}

	private static void setup(Bridge bridge, int width, int height) {
		glFinish();
		if (depthTex != 0) glDeleteTextures(new int[]{depthTex, mvecTex, hudlessTex});
		for (int m : mems) if (m != 0) glDeleteMemoryObjectsEXT(m);
		long[] t = bridge.fgInputs(width, height);
		depthTex = FrameWarp.importShared(t[0], t[3], GL_R32F, width, height);
		mems[0] = FrameWarp.lastMem;
		mvecTex = FrameWarp.importShared(t[1], t[4], GL_RG16F, width, height);
		mems[1] = FrameWarp.lastMem;
		hudlessTex = FrameWarp.importShared(t[2], t[5], GL_RGBA8, width, height);
		mems[2] = FrameWarp.lastMem;
		if (fbo == 0) {
			fbo = glCreateFramebuffers();
			readFbo = glCreateFramebuffers();
			program = program();
		}
		glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT0, depthTex, 0);
		glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT1, mvecTex, 0);
		glNamedFramebufferDrawBuffers(fbo, new int[]{GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
		w = width;
		h = height;
		havePrev = false;
		FrameWarp.LOG.info("frame generation inputs {}x{}", width, height);
	}

	private static int program() {
		int vs = FrameWarp.shader(GL_VERTEX_SHADER, """
				#version 330 core
				void main() {
				    vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
				    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
				}""");
		// Output row y is D3D row y from the top, which is GL row (h - 1 - y). Motion: from this pixel to where the
		// same world point was last frame, in pixels, y down. The first-person hand moves with the camera: zero.
		int fs = FrameWarp.shader(GL_FRAGMENT_SHADER, """
				#version 330 core
				uniform sampler2D depthTex;
				uniform sampler2D withHandDepthTex;
				uniform sampler2D noHandDepthTex;
				uniform mat4 clipToPrev;
				uniform vec2 outPx;
				uniform float handScale;  // Iris's hand depth copies are not cropped by overscan: map this pixel into them
				layout(location = 0) out vec4 outDepth;
				layout(location = 1) out vec4 outMotion;
				void main() {
				    // Output is window-sized; depth may be smaller (Render Scale): fetch the nearest depth texel.
				    vec2 outSize = outPx;
				    vec2 uv = vec2(gl_FragCoord.x, outSize.y - gl_FragCoord.y) / outSize;
				    ivec2 size = textureSize(depthTex, 0);
				    ivec2 src = min(ivec2(uv * vec2(size)), size - 1);
				    float d = texelFetch(depthTex, src, 0).r;
				    outDepth = vec4(d, 0.0, 0.0, 1.0);
				    vec4 prev = clipToPrev * vec4(uv * 2.0 - 1.0, d, 1.0);
				    vec2 motion = prev.w > 0.0 ? ((prev.xy / prev.w) * 0.5 + 0.5 - uv) * outSize : vec2(0.0);
				    vec2 hsz = vec2(textureSize(withHandDepthTex, 0));
				    ivec2 hsrc = ivec2((vec2(src) + 0.5 - hsz * 0.5) / handScale + hsz * 0.5);
				    bool hand = texelFetch(withHandDepthTex, hsrc, 0).r != texelFetch(noHandDepthTex, hsrc, 0).r;
				    outMotion = vec4(hand ? vec2(0.0) : vec2(motion.x, -motion.y), 0.0, 1.0);
				}""");
		int p = glCreateProgram();
		glAttachShader(p, vs);
		glAttachShader(p, fs);
		glLinkProgram(p);
		glDeleteShader(vs);
		glDeleteShader(fs);
		if (glGetProgrami(p, GL_LINK_STATUS) != GL_TRUE) throw new IllegalStateException("motion vector shader: " + glGetProgramInfoLog(p));
		glProgramUniform1i(p, glGetUniformLocation(p, "depthTex"), 0);
		glProgramUniform1i(p, glGetUniformLocation(p, "withHandDepthTex"), 1);
		glProgramUniform1i(p, glGetUniformLocation(p, "noHandDepthTex"), 2);
		return p;
	}
}
