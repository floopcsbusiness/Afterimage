package dev.framewarp;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** FFM calls into fwbridge.dll. See bridge/src/fwbridge.h for the contract. */
final class Bridge {
	/** Handles and sizes from fw_resize (FwShared). */
	record Shared(long color, long depth, long output, long colorSize, long depthSize, long outputSize, long fence, long mask, long maskSize) {}

	private final MethodHandle init, resize, begin, latch, timeouts, status, presentInit, presentResize, present;
	private final MethodHandle slEnable, fgAvailable, fgInputs, frameBegin, frameRenderStart, fgConstants, fgSet, fgState, fgMax;
	private final MethodHandle gpuVendor, fsrEnable, fgBackend, antiLag2, lowLatency, latencyMode, warpAvailable;
	private final MemorySegment fgOut = Arena.global().allocate(48), fgMats = Arena.global().allocate(JAVA_FLOAT, 64 + 9), fgPresented = Arena.global().allocate(JAVA_INT);
	private final MemorySegment presentOut = Arena.global().allocate(16);
	private final MemorySegment mats = Arena.global().allocate(JAVA_FLOAT, 64);
	private final MemorySegment shared = Arena.global().allocate(72);

	Bridge(Path dll) {
		SymbolLookup lib = SymbolLookup.libraryLookup(dll, Arena.global());
		Linker l = Linker.nativeLinker();
		init = l.downcallHandle(lib.findOrThrow("fw_init"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
		resize = l.downcallHandle(lib.findOrThrow("fw_resize"), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
		begin = l.downcallHandle(lib.findOrThrow("fw_warp_begin"), FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, ADDRESS, ADDRESS));
		latch = l.downcallHandle(lib.findOrThrow("fw_warp_latch"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
		timeouts = l.downcallHandle(lib.findOrThrow("fw_latch_timeouts"), FunctionDescriptor.of(JAVA_LONG));
		status = l.downcallHandle(lib.findOrThrow("fw_status"), FunctionDescriptor.of(ADDRESS));
		presentInit = l.downcallHandle(lib.findOrThrow("fw_present_init"), FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
		presentResize = l.downcallHandle(lib.findOrThrow("fw_present_resize"), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
		present = l.downcallHandle(lib.findOrThrow("fw_present"), FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT));
		slEnable = l.downcallHandle(lib.findOrThrow("fw_streamline_enable"), FunctionDescriptor.ofVoid(ADDRESS));
		fgAvailable = l.downcallHandle(lib.findOrThrow("fw_fg_available"), FunctionDescriptor.of(JAVA_INT));
		fgInputs = l.downcallHandle(lib.findOrThrow("fw_fg_inputs"), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
		frameBegin = l.downcallHandle(lib.findOrThrow("fw_frame_begin"), FunctionDescriptor.ofVoid());
		frameRenderStart = l.downcallHandle(lib.findOrThrow("fw_frame_render_start"), FunctionDescriptor.ofVoid());
		fgConstants = l.downcallHandle(lib.findOrThrow("fw_fg_constants"), FunctionDescriptor.of(JAVA_INT,
				ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT));
		fgSet = l.downcallHandle(lib.findOrThrow("fw_fg_set"), FunctionDescriptor.of(JAVA_INT, JAVA_INT));
		fgMax = l.downcallHandle(lib.findOrThrow("fw_fg_max"), FunctionDescriptor.of(JAVA_INT));
		gpuVendor = l.downcallHandle(lib.findOrThrow("fw_gpu_vendor"), FunctionDescriptor.of(JAVA_INT));
		fsrEnable = l.downcallHandle(lib.findOrThrow("fw_fsr_enable"), FunctionDescriptor.ofVoid(ADDRESS));
		fgBackend = l.downcallHandle(lib.findOrThrow("fw_fg_backend"), FunctionDescriptor.of(JAVA_INT));
		antiLag2 = l.downcallHandle(lib.findOrThrow("fw_antilag2"), FunctionDescriptor.of(JAVA_INT));
		lowLatency = l.downcallHandle(lib.findOrThrow("fw_low_latency"), FunctionDescriptor.ofVoid(JAVA_INT));
		latencyMode = l.downcallHandle(lib.findOrThrow("fw_latency_mode"), FunctionDescriptor.of(JAVA_INT));
		warpAvailable = l.downcallHandle(lib.findOrThrow("fw_warp_available"), FunctionDescriptor.of(JAVA_INT));
		fgState = l.downcallHandle(lib.findOrThrow("fw_fg_state"), FunctionDescriptor.of(JAVA_INT, ADDRESS));
	}

	String status() {
		try {
			return ((MemorySegment) status.invokeExact()).reinterpret(1024).getString(0);
		} catch (Throwable t) {
			return t.toString();
		}
	}

	void init(Path latewarpDir, Path logDir, byte[] luid) {
		try (Arena a = Arena.ofConfined()) {
			MemorySegment warpDir = latewarpDir == null ? a.allocateFrom("", StandardCharsets.UTF_16LE) : wide(a, latewarpDir);  // invokeExact types a ?: as Object
			int r = (int) init.invokeExact(warpDir, wide(a, logDir), a.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, luid));
			if (r != 0) throw new IllegalStateException("fw_init: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	Shared resize(int w, int h) {
		try {
			if ((int) resize.invokeExact(w, h, shared) != 0) throw new IllegalStateException("fw_resize: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
		return new Shared(shared.get(JAVA_LONG, 0), shared.get(JAVA_LONG, 8), shared.get(JAVA_LONG, 16),
				shared.get(JAVA_LONG, 24), shared.get(JAVA_LONG, 32), shared.get(JAVA_LONG, 40), shared.get(JAVA_LONG, 48),
				shared.get(JAVA_LONG, 56), shared.get(JAVA_LONG, 64));
	}

	/** Queues the warp; the GPU runs it once latch() gives it a camera. Matrices in JOML layout. False if it failed. */
	boolean begin(long waitValue, long signalValue, float[] renderedView, float[] renderedProj) {
		MemorySegment.copy(renderedView, 0, mats, JAVA_FLOAT, 0, 16);
		MemorySegment.copy(renderedProj, 0, mats, JAVA_FLOAT, 64, 16);
		try {
			return (int) begin.invokeExact(waitValue, signalValue, mats, mats.asSlice(64)) == 0;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Target camera for the queued warp. False if nothing was waiting (none queued, or the watchdog released it). */
	boolean latch(float[] targetView, float[] targetProj) {
		MemorySegment.copy(targetView, 0, mats, JAVA_FLOAT, 128, 16);
		MemorySegment.copy(targetProj, 0, mats, JAVA_FLOAT, 192, 16);
		try {
			return (int) latch.invokeExact(mats.asSlice(128), mats.asSlice(192)) == 1;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Warps the bridge's 50 ms watchdog had to release unwarped. */
	long timeouts() {
		try {
			return (long) timeouts.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Swap chain on the window (hwnd == 0: resize the existing one). Returns {texture handle, size}. */
	long[] presentTexture(long hwnd, int w, int h) {
		try {
			int r = hwnd != 0 ? (int) presentInit.invokeExact(hwnd, w, h, presentOut, presentOut.asSlice(8))
					: (int) presentResize.invokeExact(w, h, presentOut, presentOut.asSlice(8));
			if (r != 0) throw new IllegalStateException("present setup: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
		return new long[]{presentOut.get(JAVA_LONG, 0), presentOut.get(JAVA_LONG, 8)};
	}

	boolean present(long waitValue, long signalValue, int syncInterval) {
		try {
			return (int) present.invokeExact(waitValue, signalValue, syncInterval) == 0;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	void streamlineEnable(Path dir) {
		try {
			slEnable.invokeExact(wide(Arena.global(), dir));  // the bridge keeps a copy; global arena keeps it simple
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Folder with AMD's FSR DLLs; FSR is used when Streamline is not. Call before init. */
	void fsrEnable(Path dir) {
		try {
			fsrEnable.invokeExact(wide(Arena.global(), dir));
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** 0 none, 1 DLSS-G, 2 FSR 3.1. */
	int fgBackend() {
		try {
			return (int) fgBackend.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** False without NVIDIA Frame Warp (no nvngx_latewarp.dll, or a GPU it doesn't support). */
	boolean warpAvailable() {
		try {
			return (int) warpAvailable.invokeExact() == 1;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	void lowLatency(boolean on) {
		try {
			lowLatency.invokeExact(on ? 1 : 0);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** 0 none (use the mod's own limiter), 1 Reflex via Streamline, 2 Reflex via NVAPI, 3 Anti-Lag 2. */
	int latencyMode() {
		try {
			return (int) latencyMode.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	boolean antiLag2() {
		try {
			return (int) antiLag2.invokeExact() == 1;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	boolean fgAvailable() {
		try {
			return (int) fgAvailable.invokeExact() == 1;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** {depth, mvec, hudless handles, then their sizes}. */
	long[] fgInputs(int w, int h) {
		try {
			if ((int) fgInputs.invokeExact(w, h, fgOut) != 0) throw new IllegalStateException("fw_fg_inputs: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
		long[] r = new long[6];
		for (int i = 0; i < 6; i++) r[i] = fgOut.get(JAVA_LONG, i * 8L);
		return r;
	}

	void frameBegin() {
		try {
			frameBegin.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	void frameRenderStart() {
		try {
			frameRenderStart.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** m: viewToClip, clipToView, clipToPrevClip, prevClipToClip (16 each), then up, right, fwd (3 each). */
	boolean fgConstants(float[] m, float near, float far, float fov, float aspect, boolean reset) {
		MemorySegment.copy(m, 0, fgMats, JAVA_FLOAT, 0, 73);
		try {
			return (int) fgConstants.invokeExact(fgMats, fgMats.asSlice(64), fgMats.asSlice(128), fgMats.asSlice(192),
					fgMats.asSlice(256), fgMats.asSlice(268), fgMats.asSlice(280), near, far, fov, aspect, reset ? 1 : 0) == 1;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** framesToGenerate: 0 = off, 1 = 2x, 2 = 3x, 3 = 4x. */
	boolean fgSet(int framesToGenerate) {
		try {
			return (int) fgSet.invokeExact(framesToGenerate) == 0;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Most frames this GPU generates per rendered frame: 1 on RTX 40, more on RTX 50. */
	int fgMax() {
		try {
			return (int) fgMax.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** PCI vendor id of the GPU fw_init bound to: 0x10DE NVIDIA, 0x1002/0x1022 AMD, 0x8086 Intel, 0 if not initialized. */
	int gpuVendor() {
		try {
			return (int) gpuVendor.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** {DLSS-G status, frames presented since the last call}. */
	int[] fgState() {
		try {
			int st = (int) fgState.invokeExact(fgPresented);
			return new int[]{st, fgPresented.get(JAVA_INT, 0)};
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	private static MemorySegment wide(Arena a, Path p) {
		return a.allocateFrom(p.toAbsolutePath().toString(), StandardCharsets.UTF_16LE);
	}
}
