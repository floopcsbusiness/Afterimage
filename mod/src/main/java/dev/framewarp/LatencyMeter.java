package dev.framewarp;

import static org.lwjgl.opengl.GL33C.*;

/**
 * Software input latency: from the input poll whose mouse movement a displayed frame shows, to the GPU finishing that
 * frame. Warp off: the poll at the start of the frame. Warp on: the poll at the start of the NEXT frame, whose camera
 * the warp latched. GPU completion is a GL timestamp query right before SwapBuffers, converted to the CPU clock.
 * Not included, and about the same with the warp on or off: mouse hardware and USB, the wait until the next poll, and
 * the display (present queue, scan-out, pixel response). So these numbers are below true end-to-end latency.
 */
public final class LatencyMeter {
	private static final int RING = 16;
	private static final int[] query = new int[RING];
	private static final long[] frameStart = new long[RING];  // the frame's own input poll
	private static final long[] inputNanos = new long[RING];  // input it shows; 0 = warp still waiting for its latch
	private static final boolean[] warped = new boolean[RING], used = new boolean[RING];
	private static int frame;                                 // ring index of the frame being built
	private static long pollNanos, gpuToCpu, lastCalib;
	private static boolean started;

	// 1 s windows, kept per mode so on and off can be compared after a toggle.
	private static long windowStart;
	private static int windowFrames, nOn, nOff;
	private static double sumOn, sumOff, maxOn, maxOff;
	static double fps, latOn = Double.NaN, latOff = Double.NaN, worstOn = Double.NaN, worstOff = Double.NaN;

	private LatencyMeter() {}

	/** Start of runTick, right after Minecraft polled input. */
	public static void onPoll() {
		pollNanos = System.nanoTime();
	}

	/** A warp was queued for the frame being built. */
	static void onWarpQueued() {
		warped[frame] = true;
	}

	/** The previous frame's warp was released: with this frame's newer camera, or unmoved (third person, failure). */
	static void onLatched(boolean newerCamera) {
		int prev = (frame + RING - 1) % RING;
		if (used[prev] && warped[prev] && inputNanos[prev] == 0) inputNanos[prev] = newerCamera ? pollNanos : frameStart[prev];
	}

	/** Right before SwapBuffers. */
	public static void onPresent() {
		if (!started) {
			glGenQueries(query);
			started = true;
		}
		long now = System.nanoTime();
		if (now - lastCalib > 1_000_000_000L) {
			gpuToCpu = now - glGetInteger64(GL_TIMESTAMP);  // GPU clock vs CPU clock, refreshed every second
			lastCalib = now;
		}
		collect();

		int f = frame;
		glQueryCounter(query[f], GL_TIMESTAMP);
		used[f] = true;
		frameStart[f] = pollNanos;
		inputNanos[f] = warped[f] ? 0 : pollNanos;
		frame = (f + 1) % RING;
		if (used[frame]) used[frame] = false;  // ring overrun (GPU 16 frames behind): drop the oldest sample
		warped[frame] = false;

		windowFrames++;
		if (windowStart == 0) windowStart = now;
		if (now - windowStart >= 1_000_000_000L) {
			fps = windowFrames * 1e9 / (now - windowStart);
			if (nOn > 0) { latOn = sumOn / nOn; worstOn = maxOn; }
			if (nOff > 0) { latOff = sumOff / nOff; worstOff = maxOff; }
			windowStart = now;
			windowFrames = nOn = nOff = 0;
			sumOn = sumOff = maxOn = maxOff = 0;
		}
	}

	/** Reads finished queries, oldest first, without waiting for the GPU. */
	private static void collect() {
		int newest = (frame + RING - 1) % RING;
		for (int i = 0; i < RING; i++) {
			int f = (frame + i) % RING;
			if (!used[f]) continue;
			if (inputNanos[f] == 0) {
				if (f == newest) return;          // its latch comes at the start of the next frame
				inputNanos[f] = frameStart[f];    // never latched (mod turned off meanwhile): it showed its own input
			}
			if (glGetQueryObjecti(query[f], GL_QUERY_RESULT_AVAILABLE) == GL_FALSE) return;  // newer ones are not done either
			double ms = (glGetQueryObjecti64(query[f], GL_QUERY_RESULT) + gpuToCpu - inputNanos[f]) / 1e6;
			used[f] = false;
			if (ms <= 0 || ms > 500) continue;  // calibration glitch or a stall, not a latency sample
			if (warped[f]) { sumOn += ms; nOn++; maxOn = Math.max(maxOn, ms); }
			else { sumOff += ms; nOff++; maxOff = Math.max(maxOff, ms); }
		}
	}
}
